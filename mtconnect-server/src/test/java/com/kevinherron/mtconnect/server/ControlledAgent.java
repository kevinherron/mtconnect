package com.kevinherron.mtconnect.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * A loopback HTTP agent with one independently controlled snapshot per test step. Each snapshot
 * changes all observations. The stream stays empty between steps so a polling client cannot advance
 * without consuming the next change.
 */
final class ControlledAgent implements AutoCloseable {
  private static final Pattern FROM = Pattern.compile("(?:^|&)from=(\\d+)");
  private final HttpServer server;
  private volatile Frame frame;
  volatile boolean partialInventory;

  private record Frame(Snapshot snapshot, int first) {
    int last() {
      return first + 6 + (snapshot.fault ? 1 : 0) + (snapshot.extraItem ? 1 : 0);
    }
  }

  ControlledAgent() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/agent/", this::respond);
    server.start();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/agent/";
  }

  void publish(Snapshot next) {
    Frame previous = frame;
    int first =
        previous == null || previous.snapshot.instance != next.instance ? 1 : previous.last() + 1;
    frame = new Frame(next, first);
  }

  void disconnect() {
    frame = null;
  }

  private void respond(HttpExchange exchange) throws IOException {
    try (exchange) {
      Frame current = frame;
      if (current == null) {
        exchange.sendResponseHeaders(503, -1);
        return;
      }

      String operation = exchange.getRequestURI().getPath().substring("/agent/".length());
      String body =
          switch (operation) {
            case "probe" -> current.snapshot.devices();
            case "current" -> current.snapshot.streams(current, false);
            case "sample" -> {
              var from = FROM.matcher(exchange.getRequestURI().getQuery());
              if (!from.find()) {
                exchange.sendResponseHeaders(400, -1);
                yield null;
              }
              yield current.snapshot.streams(
                  current, Integer.parseInt(from.group(1)) > current.last());
            }
            case "assets", "asset/tool-1" -> current.snapshot.assets(partialInventory);
            default -> {
              exchange.sendResponseHeaders(404, -1);
              yield null;
            }
          };

      if (body != null) {
        byte[] bytes = body.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/xml");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    }
  }

  @Override
  public void close() {
    server.stop(0);
  }

  record Snapshot(
      int instance, int revision, String position, boolean fault, boolean extraItem, boolean tool) {
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00.123456Z");

    Instant time() {
      return BASE.plusSeconds(revision);
    }

    private String envelope(String family, String header, String body) {
      return """
<MTConnect%1$s xmlns="urn:mtconnect.org:MTConnect%1$s:2.0">
  <Header sender="test" version="2.0" creationTime="%2$s" instanceId="%3$d" deviceModelChangeTime="%4$s" %5$s/>
  <%1$s>%6$s</%1$s>
</MTConnect%1$s>
"""
          .formatted(
              family, time(), instance, extraItem ? BASE.plusSeconds(1) : BASE, header, body);
    }

    private String devices() {
      String model =
          """
<Device id="dev" uuid="machine" name="Mill">
  <DataItems>
    <DataItem id="av" type="AVAILABILITY" category="EVENT"/>
    <DataItem id="changed" type="ASSET_CHANGED" category="EVENT"/>
    <DataItem id="removed" type="ASSET_REMOVED" category="EVENT"/>
    <DataItem id="msg" type="MESSAGE" category="EVENT"/>
    <DataItem id="alarm" type="SYSTEM" category="CONDITION"/>
    %s
  </DataItems>
  <Components>
    <Axes id="axes">
      <Components>
        <Linear id="x" name="X">
          <DataItems>
            <DataItem id="path" type="PATH_POSITION" units="MILLIMETER_3D" category="SAMPLE"/>
            <DataItem id="xpos" type="POSITION" subType="ACTUAL" units="MILLIMETER" category="SAMPLE"/>
          </DataItems>
        </Linear>
        <Linear id="y" name="Y"/>
      </Components>
    </Axes>
  </Components>
</Device>
"""
              .formatted(
                  extraItem
                      ? """
                      <DataItem id="temp" type="TEMPERATURE" units="CELSIUS" category="SAMPLE"
                                representation="TIME_SERIES" sampleRate="1000"/>
                      """
                      : "");

      return envelope(
          "Devices",
          "bufferSize=\"1024\" assetBufferSize=\"16\" assetCount=\"" + (tool ? 1 : 0) + "\"",
          model);
    }

    private String streams(Frame frame, boolean empty) {
      int seq = frame.first;
      String header =
          """
          bufferSize="1024" firstSequence="1" lastSequence="%d" nextSequence="%d"
          """
              .strip()
              .formatted(frame.last(), frame.last() + 1);
      if (empty) return envelope("Streams", header, "");

      String stream =
          """
          <DeviceStream name="Mill" uuid="machine">
            <ComponentStream component="Device" componentId="dev">
              %s
              <Events>%s</Events>
              <Condition>%s</Condition>
            </ComponentStream>
            <ComponentStream component="Linear" componentId="x" name="X">
              <Samples>%s</Samples>
            </ComponentStream>
          </DeviceStream>
          """
              .formatted(
                  temperature(frame.last()),
                  events(seq),
                  condition(seq + 4),
                  samples(seq + (fault ? 6 : 5)));

      return envelope("Streams", header, stream);
    }

    private String condition(int first) {
      return fault
          ? """
<Fault dataItemId="alarm" timestamp="%1$s" sequence="%2$d" type="SYSTEM" nativeCode="X99">Overtravel</Fault>
<Warning dataItemId="alarm" timestamp="%1$s" sequence="%3$d" type="SYSTEM" nativeCode="Y55">Low pressure</Warning>
"""
              .formatted(time(), first, first + 1)
          : """
              <Normal dataItemId="alarm" timestamp="%s" sequence="%d" type="SYSTEM">Ready</Normal>
              """
              .formatted(time(), first);
    }

    private String temperature(int sequence) {
      return extraItem
          ? """
              <Samples>
                <TemperatureTimeSeries dataItemId="temp" timestamp="%s" sequence="%d"
                    sampleCount="3" sampleRate="1000">%d %d %d</TemperatureTimeSeries>
              </Samples>
              """
              .formatted(time(), sequence, revision + 24, revision + 25, revision + 26)
          : "";
    }

    private String events(int first) {
      return """
<Availability dataItemId="av" timestamp="%1$s" sequence="%2$d">AVAILABLE</Availability>
<AssetChanged dataItemId="changed" timestamp="%1$s" sequence="%3$d" assetType="CuttingTool">%4$s</AssetChanged>
<AssetRemoved dataItemId="removed" timestamp="%1$s" sequence="%5$d" assetType="CuttingTool">%6$s</AssetRemoved>
<Message dataItemId="msg" timestamp="%1$s" sequence="%7$d" nativeCode="P">Part %8$d</Message>
"""
          .formatted(
              time(),
              first,
              first + 1,
              tool ? "tool-1" : "UNAVAILABLE",
              first + 2,
              tool ? "UNAVAILABLE" : "tool-1",
              first + 3,
              revision);
    }

    private String samples(int first) {
      return """
      <PathPosition dataItemId="path" timestamp="%s" sequence="%d">1 2 3</PathPosition>
      <Position dataItemId="xpos" timestamp="%s" sequence="%d" subType="ACTUAL">%s</Position>
      """
          .formatted(time(), first, time(), first + 1, position);
    }

    private String assets(boolean partial) {
      String asset =
          """
<CuttingTool assetId="tool-1" deviceUuid="machine" timestamp="%s" toolId="T1" serialNumber="86">
  <CuttingToolLifeCycle>
    <CutterStatus><Status>AVAILABLE</Status></CutterStatus>
    <ToolLife type="MINUTES" countDirection="DOWN" initial="100" limit="10">%d</ToolLife>
  </CuttingToolLifeCycle>
</CuttingTool>
"""
              .formatted(time(), 100 - revision * 14);
      return envelope(
          "Assets",
          "assetBufferSize=\"16\" assetCount=\"" + (tool ? 1 : 0) + "\"",
          tool && !partial ? asset : "");
    }
  }
}
