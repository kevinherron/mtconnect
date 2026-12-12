package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.Fixtures.decode;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import javax.xml.namespace.QName;
import org.junit.jupiter.api.Test;

class XmlElementTest {
  @Test
  void toXmlRoundTripsNamespacesDefaultOverridesEscapingAndMixedContent() throws IOException {
    String wrapper =
        """
        <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.7" xmlns:v="urn:vendor">
          <Header instanceId="1"/>
          <Assets>%s</Assets>
        </MTConnectAssets>""";
    String assetXml =
        """
        <v:Tool assetId="t1" timestamp="2025-01-02T03:04:05Z"
            note="a &amp; b &lt; c &gt; &quot;d&quot;&#xD;&#xA;&#x9;end" v:tag="x&lt;y">
          before &amp; &lt;tag&gt;&#xD;
          <StandardChild xmlns="urn:other">inner &amp; &gt;</StandardChild>
          middle
          <Unqualified xmlns="">plain</Unqualified>
          <Empty/>
          after
        </v:Tool>""";

    Asset parsed = ((Assets) decode(wrapper.formatted(assetXml))).assets().get(0);
    String serialized = parsed.element().toXml();
    Asset reparsed = ((Assets) decode(wrapper.formatted(serialized))).assets().get(0);

    assertEquals(parsed, reparsed);
    assertEquals("a & b < c > \"d\"\r\n\tend", reparsed.element().attribute("note"));
    assertEquals("x<y", reparsed.element().attributes().get(new QName("urn:vendor", "tag")));
    assertTrue(reparsed.element().text().contains("before & <tag>\r"));
    assertEquals("inner & >", reparsed.element().child("StandardChild").orElseThrow().text());
    assertEquals(
        "", reparsed.element().child("Unqualified").orElseThrow().name().getNamespaceURI());
  }

  @Test
  void toXmlSerializesStandaloneChildWithInheritedNamespaces() throws IOException {
    String xml =
        """
        <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.7" xmlns:v="urn:vendor">
          <Header instanceId="1"/>
          <Assets>
            <CuttingTool assetId="c1" timestamp="2025-01-02T03:04:05Z">
              <v:Payload v:code="42">ok</v:Payload>
            </CuttingTool>
          </Assets>
        </MTConnectAssets>""";
    XmlElement payload =
        ((Assets) decode(xml)).assets().get(0).element().child("Payload").orElseThrow();
    String standalone = payload.toXml();
    assertTrue(standalone.contains("xmlns:v=\"urn:vendor\""));
    assertTrue(standalone.contains("xmlns=\"urn:mtconnect.org:MTConnectAssets:2.7\""));

    String wrapper =
        """
        <MTConnectAssets xmlns="urn:mtconnect.org:MTConnectAssets:2.7">
          <Header instanceId="1"/>
          <Assets><CuttingTool assetId="c1" timestamp="2025-01-02T03:04:05Z">%s</CuttingTool></Assets>
        </MTConnectAssets>""";
    XmlElement reparsed =
        ((Assets) decode(wrapper.formatted(standalone)))
            .assets()
            .get(0)
            .element()
            .child("Payload")
            .orElseThrow();
    assertEquals(payload, reparsed);
  }

  @Test
  void textConcatenationHandlesEmptySingleAndMultipleSegments() {
    var emptyChild = new XmlElement(new QName("C"), Map.of(), Map.of(), List.of(""), List.of());

    var allEmpty =
        new XmlElement(
            new QName("P"),
            Map.of(),
            Map.of(),
            List.of("", "", ""),
            List.of(emptyChild, emptyChild));
    assertEquals("", allEmpty.text());

    var singleText = "only-segment";
    var oneNonEmpty =
        new XmlElement(
            new QName("P"),
            Map.of(),
            Map.of(),
            List.of("", singleText, ""),
            List.of(emptyChild, emptyChild));
    assertSame(singleText, oneNonEmpty.text());

    var multiple =
        new XmlElement(
            new QName("P"),
            Map.of(),
            Map.of(),
            List.of("a", "b", "c"),
            List.of(emptyChild, emptyChild));
    assertEquals("abc", multiple.text());
  }

  @Test
  void childrenLookupsReturnUnmodifiableListsAndUnqualifiedInternsStandardNames() {
    var a1 = new XmlElement(new QName("A"), Map.of(), Map.of(), List.of("1"), List.of());
    var a2 = new XmlElement(new QName("A"), Map.of(), Map.of(), List.of("2"), List.of());
    var b1 = new XmlElement(new QName("B"), Map.of(), Map.of(), List.of("3"), List.of());
    var parent =
        new XmlElement(
            new QName("Root"),
            Map.of(XmlElement.unqualified("dataItemId"), "x"),
            Map.of(),
            List.of("", "", "", ""),
            List.of(a1, b1, a2));

    assertEquals(List.of(), parent.children("Missing"));
    assertEquals(List.of(b1), parent.children("B"));
    assertEquals(List.of(a1, a2), parent.children("A"));
    assertThrows(UnsupportedOperationException.class, () -> parent.children("A").clear());
    assertThrows(UnsupportedOperationException.class, () -> parent.children("B").clear());
    assertEquals("x", parent.attribute("dataItemId"));
    assertSame(XmlElement.unqualified("sequence"), XmlElement.unqualified("sequence"));
    assertEquals(new QName("customVendorAttr"), XmlElement.unqualified("customVendorAttr"));
  }
}
