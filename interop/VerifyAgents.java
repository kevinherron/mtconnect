import com.kevinherron.mtconnect.AgentException;
import com.kevinherron.mtconnect.DataItem;
import com.kevinherron.mtconnect.Devices;
import com.kevinherron.mtconnect.Errors;
import com.kevinherron.mtconnect.MtConnectClient;
import com.kevinherron.mtconnect.MtConnectDocument;
import com.kevinherron.mtconnect.MtConnectXml;
import com.kevinherron.mtconnect.Query;
import com.kevinherron.mtconnect.Streams;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;

/** Opt-in black-box client checks against interop/compose.yaml. */
public class VerifyAgents {
  public static void main(String[] args) throws Exception {
    verifyCaptures();
    if (args.length == 1 && args[0].equals("--offline")) return;
    if (args.length != 0)
      throw new IllegalArgumentException("Usage: VerifyAgents.java [--offline]");

    verify(15000, "2.3", "Mazak");
    verify(15001, "2.7", "Robot");
    verify(15002, "1.3", "Wash");
  }

  private static void verifyCaptures() throws IOException {
    var probe = (Devices) capture("legacy-probe.xml");
    var pump =
        probe.devices().get(0).walk().filter(c -> c.id().equals("pump")).findFirst().orElseThrow();
    check(
        pump.element().name().getNamespaceURI().equals("urn:example.org:PumpDevices:1.0"),
        "Lost vendor component namespace");

    var washer = (Streams) capture("legacy-current.xml");
    var fault =
        washer.observations().stream()
            .filter(o -> o.type().equals("Fault"))
            .findFirst()
            .orElseThrow();
    check(
        "P01".equals(fault.conditionId()) && fault.componentId().equals(pump.id()),
        "Lost fault source");

    var robot = (Streams) capture("dotnet-robot.xml");
    check(
        robot.header().instanceId().equals(new BigInteger("17970178347853005")),
        "Truncated instance ID");

    // This release puts an empty deviceModelChangeTime in its MTConnectError header.
    var error = (Errors) capture("dotnet-error.xml");
    check(error.errors().get(0).code().equals("NO_DEVICE"), "Lost error code");
    System.out.println("Four saved XML captures OK");
  }

  private static MtConnectDocument capture(String file) throws IOException {
    try (var input = Files.newInputStream(Path.of("interop", "fixtures", file))) {
      return MtConnectXml.parse(input);
    }
  }

  private static void verify(int port, String schema, String deviceName) throws Exception {
    URI base = URI.create("http://127.0.0.1:" + port);
    try (var client = MtConnectClient.builder(base).timeout(Duration.ofSeconds(8)).build()) {
      var probe = client.probe();
      check(schema.equals(probe.schemaVersion()), "Unexpected probe schema at " + base);

      var device =
          probe.devices().stream()
              .filter(d -> deviceName.equals(d.name()))
              .findFirst()
              .orElseThrow(() -> new AssertionError("Missing device " + deviceName));
      Set<String> ids =
          device
              .walk()
              .flatMap(c -> c.dataItems().stream())
              .map(DataItem::id)
              .collect(Collectors.toSet());

      var current = client.current(Query.empty().device(deviceName));
      check(!current.observations().isEmpty(), "Empty " + deviceName + " snapshot");
      for (var observation : current.observations()) {
        check(device.uuid().equals(observation.deviceUuid()), "Device selection ignored");
        check(ids.contains(observation.dataItemId()), "Unresolved " + observation.dataItemId());
      }

      if (deviceName.equals("Wash")) {
        var speed =
            current.observations().stream()
                .filter(o -> o.dataItemId().equals("speed"))
                .findFirst()
                .orElseThrow();
        check(
            speed.element().name().getNamespaceURI().equals("urn:example.org:PumpStreams:1.0"),
            "Lost PumpSpeed namespace");
        check(speed.numbers()[0] >= 1200, "Unexpected pump speed");
      }

      var assets = client.assets().assets();
      if (deviceName.equals("Mazak")) {
        var tool =
            assets.stream()
                .filter(a -> a.type().equals("CuttingTool"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing cutting tool in replay"));
        var byId = client.assets(Query.empty().assetIds(tool.id())).assets();
        check(byId.size() == 1 && byId.get(0).id().equals(tool.id()), "Asset lookup failed");
      }

      checkError(client, schema);
      var snapshot = client.current();
      var from = snapshot.header().lastSequence().subtract(BigInteger.valueOf(7));
      var page = client.sample(from, 8);
      check(page.observations().size() == 8, "Short sample page");
      checkWindow(page, from);
      verifyMultipart(client);

      System.out.printf(
          "%s MTConnect %s, %s (%d components, %d items), %d assets, multipart OK%n",
          base, schema, deviceName, device.walk().count() - 1, ids.size(), assets.size());
    }
  }

  private static void checkError(MtConnectClient client, String schema) throws Exception {
    try {
      client.current(Query.empty().device("Missing"));
      throw new AssertionError("Expected MTConnectError");
    } catch (AgentException e) {
      // The 2016 C++ agent reports the device selection as an XPath error on HTTP 200.
      boolean legacy = schema.equals("1.3");
      check(e.statusCode() == (legacy ? 200 : 404), e.toString());
      String code = legacy ? "INVALID_XPATH" : "NO_DEVICE";
      check(e.errors() != null && code.equals(e.errors().errors().get(0).code()), e.toString());
    }
  }

  private static void verifyMultipart(MtConnectClient client) throws Exception {
    var options = Query.empty().interval(Duration.ofMillis(250));
    BigInteger next;
    try (var current = client.streamCurrent(options)) {
      check(!current.read().observations().isEmpty(), "Empty first current part");
      next = current.read().header().nextSequence();
    }

    var query = options.from(next).heartbeat(Duration.ofSeconds(1)).count(32);
    try (var samples = client.streamSample(query)) {
      int changes = 0;
      for (int i = 0; i < 12 && changes < 2; i++) {
        var part = samples.read();
        checkWindow(part, next);
        next = part.header().nextSequence();
        if (!part.observations().isEmpty()) changes++;
      }
      check(changes == 2, "No live sample updates");
    }
  }

  private static void checkWindow(Streams part, BigInteger next) {
    for (var observation : part.observations()) {
      check(observation.sequence().equals(next), "Gap at sequence " + next);
      next = next.add(BigInteger.ONE);
    }
    check(next.equals(part.header().nextSequence()), "Wrong nextSequence");
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
