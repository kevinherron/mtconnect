package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.xml.namespace.QName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MtConnectXmlTest {
  @Test
  void originalDemoProbeAndCurrent() throws IOException {
    Devices probe = (Devices) fixture("Devices");
    assertEquals("2.0", probe.schemaVersion());
    assertEquals("2.2.0.502", probe.header().version());
    assertEquals("IntelAgent", probe.header().sender());
    assertEquals(new BigInteger("1743558962"), probe.header().instanceId());
    assertEquals(
        Instant.parse("2025-04-02T01:56:02.098850Z"), probe.header().deviceModelChangeTime());
    assertEquals(3, probe.devices().size());
    assertEquals("Agent", probe.devices().get(0).type());
    assertEquals("OKUMA", probe.devices().get(1).name());
    assertEquals("OKUMA.123456", probe.devices().get(1).id());
    var ids =
        probe.devices().stream()
            .flatMap(Component::walk)
            .flatMap(c -> c.dataItems().stream())
            .map(DataItem::id)
            .toList();
    assertEquals(260, ids.size());

    Streams current = (Streams) fixture("Streams");
    assertEquals(131072L, current.header().bufferSize());
    assertEquals(260, current.observations().size());
    assertEquals(
        23,
        current
            .element()
            .child("Streams")
            .orElseThrow()
            .children("DeviceStream")
            .get(0)
            .children("ComponentStream")
            .size());
    assertEquals(4, current.observations().get(0).sequence().intValueExact());
    assertTrue(current.observations().stream().allMatch(o -> ids.contains(o.dataItemId())));
    assertEquals(new BigInteger("42870393"), current.header().nextSequence());
  }

  @Test
  void onlyAssetBufferSizeAllowsTheUnlimitedStorageSentinel() throws IOException {
    String header = "<Header instanceId='1' assetBufferSize='4294967296' assetCount='4294967295'/>";
    var devices = decode(PROBE.replace("<Header instanceId=\"1\"/>", header));
    var assets = decode("<MTConnectAssets>" + header + "<Assets/></MTConnectAssets>");
    for (var document : List.of(devices, assets)) {
      assertEquals(Header.UNLIMITED_ASSET_BUFFER_SIZE, document.header().assetBufferSize());
      assertEquals(4294967295L, document.header().assetCount());
    }

    for (String invalid :
        List.of(
            "assetBufferSize='4294967297'", "assetCount='4294967296'", "bufferSize='4294967296'")) {
      assertThrows(
          MtConnectParseException.class,
          () -> decode(PROBE.replace("<Header ", "<Header " + invalid + " ")));
    }
  }

  @Test
  void optionalHeaderFlags() throws IOException {
    var legacy = decode(PROBE).header();
    assertFalse(legacy.testIndicator());
    assertNull(legacy.validation());
    var current =
        decode(PROBE.replace("<Header ", "<Header testIndicator='1' validation='false' ")).header();
    assertTrue(current.testIndicator());
    assertEquals(Boolean.FALSE, current.validation());
  }

  @Test
  void readsStructuredErrorsWithOrWithoutLegacyCodes() throws IOException {
    var result =
        (Errors)
            decode(
                """
        <MTConnectError xmlns="urn:mtconnect.org:MTConnectError:2.7" xmlns:v="urn:extension">
          <Header instanceId="1"/>
          <Errors>
            <OutOfRange errorCode="OUT_OF_RANGE">
              <ErrorMessage>Cursor expired</ErrorMessage><URI>/sample?from=0</URI>
            </OutOfRange>
            <InvalidXPath><v:ErrorMessage>ignored</v:ErrorMessage><URI>/probe</URI></InvalidXPath>
            <v:NoDevice/>
          </Errors>
        </MTConnectError>
        """);
    assertEquals(
        List.of(
            new Errors.Problem("OUT_OF_RANGE", "Cursor expired"),
            new Errors.Problem("INVALID_XPATH", "")),
        result.errors());
  }

  @Test
  void originalDemoAssetsAndErrors() throws IOException {
    Assets inventory = (Assets) fixture("Assets");
    assertEquals(1024L, inventory.header().assetBufferSize());
    assertEquals(66L, inventory.header().assetCount());
    assertEquals(66, inventory.assets().size());
    Asset tool = inventory.assets().get(0);
    assertEquals("123456.2206", tool.id());
    assertEquals("CuttingTool", tool.type());
    assertEquals("OKUMA.123456", tool.deviceUuid());
    assertEquals("2206", tool.element().attribute("serialNumber"));
    assertTrue(tool.element().child("CuttingToolLifeCycle").isPresent());
    assertFalse(tool.removed());

    Errors errors = (Errors) fixture("Error");
    assertEquals(
        List.of(new Errors.Problem("NO_DEVICE", "Could not find the device 'foo'")),
        errors.errors());
  }

  private static MtConnectDocument fixture(String type) throws IOException {
    try (var input = MtConnectXmlTest.class.getResourceAsStream("/MTConnect" + type + "_2.0.xml")) {
      assertNotNull(input);
      return MtConnectXml.parse(input);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "1.0", "1.1", "1.2", "1.3", "1.4", "1.5", "1.6", "1.7", "1.8", "2.0", "2.1", "2.2", "2.3",
        "2.4", "2.5", "2.6", "2.7", "2.8", "3.0"
      })
  void sharedEnvelopeAcrossSchemaVersions(String version) throws IOException {
    String domain = version.equals("1.0") ? "com" : "org";
    String devices =
        PROBE.replace(
            "<MTConnectDevices>",
            "<MTConnectDevices xmlns='urn:mtconnect.%s:MTConnectDevices:%s'>"
                .formatted(domain, version));
    var model = (Devices) MtConnectXml.parse(fragmented(devices));
    assertEquals(version, model.schemaVersion());
    assertEquals("POSITION", model.devices().get(0).dataItems().get(0).type());

    String streams =
        page(2, 1, position(1))
            .replace(
                "<MTConnectStreams>",
                "<MTConnectStreams xmlns='urn:mtconnect.%s:MTConnectStreams:%s'>"
                    .formatted(domain, version));
    var sample = (Streams) MtConnectXml.parse(fragmented(streams));
    assertEquals(version, sample.schemaVersion());
    assertEquals("10", sample.observations().get(0).value());

    if (!version.equals("1.0") && !version.equals("1.1")) {
      String assets =
          """
          <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:%s">
            <Header instanceId="1"/>
            <Assets><CuttingTool assetId="123" timestamp="%s" toolId="tool"/></Assets>
          </MTConnectAssets>"""
              .formatted(version, TIME);
      var inventory = (Assets) MtConnectXml.parse(fragmented(assets));
      assertEquals(version, inventory.schemaVersion());
      assertEquals("123", inventory.assets().get(0).id());
    }

    String xml =
        """
      <m:MTConnectError xmlns:m="urn:mtconnect.%s:MTConnectError:%s">
        <m:Header instanceId="18446744073709551615" version="2.7.1.9"/>
        <m:Error errorCode="X_CODE">failure</m:Error>
      </m:MTConnectError>"""
            .formatted(domain, version);
    Errors result = (Errors) MtConnectXml.parse(fragmented(xml));
    assertEquals(version, result.schemaVersion());
    assertEquals(64, result.header().instanceId().bitLength());
    assertEquals("X_CODE", result.errors().get(0).code());
    assertThrows(UnsupportedOperationException.class, () -> result.errors().clear());
  }

  @Test
  void extendedModelAndQNameCollisions() throws IOException {
    String xml =
        """
      <MTConnectDevices xmlns="urn:mtconnect.org:MTConnectDevices:2.7" xmlns:v="urn:vendor">
        <v:Header instanceId="999"/>
        <Header instanceId="1" bufferSize="4294967295"/>
        <Devices><Device id="device" uuid="abc">
          <v:Components/>
          <Components><v:Pump id="pump" v:id="extension">
            <v:Description>Extension</v:Description>
            <Description>油</Description>
            <DataItems><DataItem id="r" type="v:RATE" category="EVENT" representation="DISCRETE">
              <v:Constraints><v:Value>OFF</v:Value></v:Constraints>
              <Constraints><Value>ON</Value></Constraints>
              <v:Definition>Vendor</v:Definition>
              <Definition><Description>Rate</Description></Definition>
            </DataItem></DataItems>
            <Compositions><Composition id="a" type="MOTOR"/></Compositions>
            <References><DataItemRef idRef="r"/></References>
          </v:Pump></Components>
        </Device></Devices>
      </MTConnectDevices>""";
    Devices devices = (Devices) MtConnectXml.parse(fragmented(xml));
    assertEquals(BigInteger.ONE, devices.header().instanceId());
    assertEquals(4294967295L, devices.header().bufferSize());
    Component pump = devices.devices().get(0).components().get(0);
    assertEquals("pump", pump.id());
    assertEquals("extension", pump.element().attributes().get(new QName("urn:vendor", "id")));
    assertEquals("油", pump.description().orElseThrow().text());
    assertEquals("Extension", pump.element().children("Description").get(0).text());
    assertEquals("MOTOR", pump.compositions().get(0).attribute("type"));
    assertEquals("r", pump.references().get(0).attribute("idRef"));
    DataItem item = pump.dataItems().get(0);
    assertTrue(item.discrete());
    assertEquals("v:RATE", item.type());
    assertEquals("urn:vendor", item.element().namespaces().get("v"));
    assertEquals("ON", item.constraints().orElseThrow().children().get(0).text());
    assertEquals("Rate", item.definition().orElseThrow().children().get(0).text());
  }

  @Test
  void assetLifecycleAndMixedExtensionContentRoundTrip() throws IOException {
    String wrapper =
        """
      <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.8"><Header instanceId="1"/>
        <Assets>%s</Assets></MTConnectAssets>""";
    String source =
        wrapper.formatted(
            """
      <v:Fixture xmlns:v="urn:vendor" assetId="f1" deviceUuid="abc" timestamp="2025-01-02T03:04:05+02:00" removed="1" hash="abc">
        <v:Geometry>before &amp; <v:X v:id="A">4</v:X> after</v:Geometry>
      </v:Fixture>""");
    Asset asset = ((Assets) decode(source)).assets().get(0);
    assertTrue(asset.removed());
    assertEquals("abc", asset.hash());
    assertEquals(Instant.parse("2025-01-02T01:04:05Z"), asset.timestamp());
    assertEquals(
        asset, ((Assets) decode(wrapper.formatted(asset.element().toXml()))).assets().get(0));
  }

  @Test
  void wireOrderDiffersFromSequenceOrder() throws IOException {
    String xml =
        streams(
            7,
            6,
            """
      <Samples>
        <v:RpmTimeSeries xmlns:v="urn:vendor" timestamp="%1$s" dataItemId="rpm" sequence="4"
          sampleCount="3" sampleRate="10" quality="VALID">0 1.5 <![CDATA[ 3 ]]></v:RpmTimeSeries>
        <Position timestamp="%1$s" dataItemId="axis" sequence="2">UNAVAILABLE</Position>
      </Samples>
      <Events>
        <Message timestamp="%1$s" dataItemId="msg" sequence="3">A &amp; B</Message>
      </Events>
      <Condition>
        <Warning timestamp="%1$s" dataItemId="motor" nativeCode="10" sequence="1">hot</Warning>
        <Fault timestamp="%1$s" dataItemId="motor" nativeCode="10" conditionId="12" sequence="5"/>
        <Unavailable timestamp="%1$s" dataItemId="motor" sequence="6"/>
      </Condition>"""
                .formatted(TIME));

    var wireOrder = new ArrayList<Integer>();
    var h =
        MtConnectXml.readObservations(
            fragmented(xml), 8192, o -> wireOrder.add(o.sequence().intValueExact()));
    assertEquals(List.of(4, 2, 3, 1, 5, 6), wireOrder);
    assertEquals(7, h.nextSequence().intValueExact());

    var values = ((Streams) MtConnectXml.parse(fragmented(xml))).observations();
    assertEquals("u", values.get(0).deviceUuid());
    assertEquals("d", values.get(0).componentId());
    assertEquals("CONDITION", values.get(0).category());
    assertEquals("10", values.get(0).conditionId());
    assertTrue(values.get(1).unavailable());
    assertEquals("A & B", values.get(2).value());
    assertEquals("RpmTimeSeries", values.get(3).type());
    assertArrayEquals(new double[] {0, 1.5, 3}, values.get(3).numbers());
    assertEquals("VALID", values.get(3).quality());
    assertEquals("12", values.get(4).conditionId());
    assertTrue(values.get(5).unavailable());
  }

  @Test
  void largeDocumentIsDeliveredBeforeEndOfStream() throws IOException {
    int size = 30000;
    byte[] xml =
        page(size + 1, size, position(1).repeat(size))
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var input = new java.io.ByteArrayInputStream(xml);
    var seen = new AtomicInteger();
    MtConnectXml.readObservations(
        input,
        xml.length,
        observation -> {
          if (seen.getAndIncrement() == 0) {
            assertTrue(input.available() > xml.length / 2);
          }
        });
    assertEquals(size, seen.get());
    assertThrows(
        MtConnectParseException.class,
        () -> MtConnectXml.parse(new java.io.ByteArrayInputStream(xml), 512));
  }

  @Test
  void unknownExtensionIdsDoNotBecomeDeclarations() throws IOException {
    String note = "<v:Note xmlns:v='urn:vendor' id='extra'>metadata</v:Note>";
    var xml =
        PROBE
            .replace("<Devices>", "<Devices>" + note)
            .replace("<DataItems>", "<DataItems>" + note)
            .replace("</Device>", "<Compositions>" + note + "</Compositions></Device>");
    Devices devices = (Devices) decode(xml);
    assertEquals(1, devices.devices().size());
    assertEquals(1, devices.devices().get(0).dataItems().size());
    assertTrue(devices.devices().get(0).compositions().isEmpty());
    assertEquals(
        "metadata",
        devices.element().child("Devices").orElseThrow().child("Note").orElseThrow().text());
    assertEquals(1, ((Streams) decode(page(2, 1, note + position(1)))).observations().size());
  }

  @Test
  void structuralBoundsApplyBeforeRetainingMetadata() {
    StringBuilder attributes = new StringBuilder();
    StringBuilder namespaces = new StringBuilder();
    for (int i = 0; i < 257; i++) {
      attributes.append(" x").append(i).append("='v'");
      namespaces.append(" xmlns:n").append(i).append("='urn:").append(i).append("'");
    }
    for (StringBuilder extensions : List.of(attributes, namespaces)) {
      String xml = PROBE.replace("<Device id", "<Device" + extensions + " id");
      assertThrows(MtConnectParseException.class, () -> decode(xml));
    }
  }

  @Test
  void malformedAndUnsafeInputIsRejected() {
    for (String source :
        List.of(
            "",
            "<html/>",
            "<MTConnectDevices/>",
            HEARTBEAT + HEARTBEAT,
            "<!DOCTYPE MTConnectDevices>" + PROBE,
            "<!DOCTYPE MTConnectDevices [<!ENTITY e SYSTEM 'file:///must-not-open'>]>"
                + PROBE.replace("Mill", "&e;"),
            PROBE.replace("<Devices>", "<Header instanceId='2'/><Devices>"),
            PROBE.replace("instanceId=\"1\"", "instanceId=\"18446744073709551616\""),
            PROBE.replace("instanceId=\"1\"", "instanceId=\"-1\""),
            PROBE.replace("id=\"x\"", ""),
            PROBE.replace(
                "<MTConnectDevices>",
                "<MTConnectDevices xmlns='urn:mtconnect.org:MTConnectAssets:2.7'>"),
            PROBE.replace("<Devices>", "<x>".repeat(150) + "</x>".repeat(150) + "<Devices>"),
            PROBE.replace(
                "</Device>", "<Compositions><Composition type='MOTOR'/></Compositions></Device>"),
            PROBE.replace(
                "</Device>", "<Compositions><Composition id='a'/></Compositions></Device>"),
            page(2, 1, position(1)).replace("uuid=\"u\"", ""),
            page(2, 1, position(1)).replace("componentId=\"d\"", ""),
            HEARTBEAT.replace("nextSequence=\"2\"", ""),
            page(2, 1, position(1)).replace(TIME, ""),
            page(2, 1, position(1)).replace(TIME, "yesterday"),
            "<MTConnectAssets><Header instanceId='1'/><Assets><File timestamp='' assetId='a'/></Assets></MTConnectAssets>")) {
      assertThrows(MtConnectParseException.class, () -> decode(source), source);
    }
  }

  @Test
  void underlyingIOExceptionRemainsATransportFailure() throws IOException {
    IOException failure = new IOException("upstream closed");
    try (InputStream input =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw failure;
          }
        }) {
      assertSame(failure, assertThrows(IOException.class, () -> MtConnectXml.parse(input)));
    }
  }

  @Test
  void namespaceValidationMatchesExactVersionPattern() {
    assertTrue(MtConnectXml.isNamespace("", "MTConnectDevices"));
    assertTrue(
        MtConnectXml.isNamespace("urn:mtconnect.com:MTConnectDevices:1.0", "MTConnectDevices"));
    assertTrue(
        MtConnectXml.isNamespace("urn:mtconnect.org:MTConnectStreams:2.7", "MTConnectStreams"));
    assertTrue(
        MtConnectXml.isNamespace("urn:mtconnect.org:MTConnectAssets:2.0.1", "MTConnectAssets"));

    assertFalse(
        MtConnectXml.isNamespace("urn:mtconnect.net:MTConnectDevices:2.0", "MTConnectDevices"));
    assertFalse(
        MtConnectXml.isNamespace("urn:mtconnect.org:MTConnectAssets:2.0", "MTConnectDevices"));
    assertFalse(
        MtConnectXml.isNamespace("urn:mtconnect.org:MTConnectDevices:2", "MTConnectDevices"));
    assertFalse(
        MtConnectXml.isNamespace("urn:mtconnect.org:MTConnectDevices:2.", "MTConnectDevices"));
    assertFalse(
        MtConnectXml.isNamespace("urn:mtconnect.org:MTConnectDevices:.2", "MTConnectDevices"));
    assertFalse(
        MtConnectXml.isNamespace("urn:mtconnect.org:MTConnectDevices:2..0", "MTConnectDevices"));
    assertFalse(
        MtConnectXml.isNamespace("urn:mtconnect.org:MTConnectDevices:2.0a", "MTConnectDevices"));
    assertFalse(
        MtConnectXml.isNamespace("urn:mtconnect.org:MTConnectDevices:2.٠", "MTConnectDevices"));
  }

  @Test
  void reuseInstanceFactoryHandlesSuccessErrorAndReleasesInputStream() throws IOException {
    var factory = MtConnectXml.createFactory(true);
    var input = bytes(page(2, 1, position(1)));
    var ref = new java.lang.ref.WeakReference<>(input);
    var first = (Streams) MtConnectXml.decode(factory, input, 8192, null);
    assertEquals("10", first.observations().get(0).value());
    input = null;
    for (int i = 0; i < 20 && ref.get() != null; i++) {
      System.gc();
    }
    assertNull(ref.get(), "Reused XMLInputFactory must not retain the previous InputStream");
    java.lang.ref.Reference.reachabilityFence(factory);

    // After a parse error on a reused factory, recreating the factory keeps parsing clean.
    assertThrows(
        MtConnectParseException.class,
        () -> MtConnectXml.decode(factory, bytes("<MTConnectStreams><broken"), 8192, null));
    var fresh = MtConnectXml.createFactory(true);
    var second = (Streams) MtConnectXml.decode(fresh, bytes(page(3, 2, position(2))), 8192, null);
    assertEquals("20", second.observations().get(0).value());
  }

  @Test
  void incrementalStreamingEnforcesLimitsPreservesNamespacesAndRejectsBadStreamsCount()
      throws IOException {
    String xml =
        """
        <MTConnectStreams xmlns="urn:mtconnect.org:MTConnectStreams:2.7">
          <Header instanceId="1" nextSequence="3"/>
          <Streams xmlns:v="urn:vendor">
            <DeviceStream uuid="u" xmlns:d="urn:dev">
              <ComponentStream componentId="c">
                <Samples>
                  <v:Custom d:tag="1" dataItemId="x" sequence="1" timestamp="%1$s">val</v:Custom>
                  <v:Ignored id="not-an-obs">skip</v:Ignored>
                  <Position dataItemId="y" sequence="2" timestamp="%1$s">20</Position>
                </Samples>
              </ComponentStream>
            </DeviceStream>
          </Streams>
        </MTConnectStreams>"""
            .formatted(TIME);

    var delivered = new ArrayList<Observation>();
    Header header = MtConnectXml.readObservations(bytes(xml), 8192, delivered::add);
    assertEquals(BigInteger.valueOf(3), header.nextSequence());
    assertEquals(2, delivered.size());
    assertEquals("urn:vendor", delivered.get(0).element().namespaces().get("v"));
    assertEquals("urn:dev", delivered.get(0).element().namespaces().get("d"));
    assertSame(delivered.get(0).timestamp(), delivered.get(1).timestamp());
    assertTrue(delivered.get(0).element().toXml().contains("xmlns:v=\"urn:vendor\""));

    String missingStreams =
        "<MTConnectStreams><Header instanceId='1' nextSequence='2'/></MTConnectStreams>";
    assertThrows(
        MtConnectParseException.class,
        () -> MtConnectXml.readObservations(bytes(missingStreams), 8192, o -> {}));

    String duplicateStreams =
        "<MTConnectStreams><Header instanceId='1' nextSequence='2'/><Streams/><Streams/></MTConnectStreams>";
    assertThrows(
        MtConnectParseException.class,
        () -> MtConnectXml.readObservations(bytes(duplicateStreams), 8192, o -> {}));

    String tooDeepInSkipped =
        "<MTConnectStreams><Header instanceId='1' nextSequence='2'/><Streams>"
            + "<v:Ext xmlns:v='urn:v'>"
            + "<x>".repeat(130)
            + "</x>".repeat(130)
            + "</v:Ext></Streams></MTConnectStreams>";
    assertThrows(
        MtConnectParseException.class,
        () -> MtConnectXml.readObservations(bytes(tooDeepInSkipped), 32768, o -> {}));
  }
}
