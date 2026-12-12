package com.kevinherron.mtconnect;

import java.io.StringWriter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.xml.namespace.QName;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;

/**
 * A read-only view of the source element, including extension attributes and subtrees. The model
 * preserves mixed content and namespace bindings. Serialization can change formatting, attribute
 * order and CDATA boundaries.
 */
public record XmlElement(
    QName name,
    Map<QName, String> attributes,
    Map<String, String> namespaces,
    List<String> textSegments,
    List<XmlElement> children) {
  public XmlElement {
    attributes = Map.copyOf(attributes);
    namespaces = Map.copyOf(namespaces);
    children = List.copyOf(children);
    textSegments = List.copyOf(textSegments);
    if (textSegments.size() != children.size() + 1) {
      throw new IllegalArgumentException("Expected text before, between and after children");
    }
  }

  /** Concatenate direct character data, excluding text inside child elements. */
  public String text() {
    return textSegments.size() == 1 ? textSegments.get(0) : String.join("", textSegments);
  }

  /** Serializes a self-contained subtree with the namespace bindings in scope at this element. */
  public String toXml() {
    var target = new StringWriter();
    try {
      var writer = XMLOutputFactory.newDefaultFactory().createXMLStreamWriter(target);
      write(writer, Map.of());
      writer.close();
      return target.toString();
    } catch (XMLStreamException e) {
      throw new IllegalStateException("Cannot serialize " + name, e);
    }
  }

  private void write(XMLStreamWriter writer, Map<String, String> inherited)
      throws XMLStreamException {
    writer.writeStartElement(name.getPrefix(), name.getLocalPart(), name.getNamespaceURI());
    for (var ns : namespaces.entrySet()) {
      if (!ns.getValue().equals(inherited.get(ns.getKey()))) {
        writer.writeNamespace(ns.getKey(), ns.getValue());
      }
    }
    for (var entry : attributes.entrySet()) {
      QName attr = entry.getKey();
      writer.writeAttribute(
          attr.getPrefix(), attr.getNamespaceURI(), attr.getLocalPart(), entry.getValue());
    }
    writer.writeCharacters(textSegments.get(0));
    for (int i = 0; i < children.size(); i++) {
      children.get(i).write(writer, namespaces);
      writer.writeCharacters(textSegments.get(i + 1));
    }
    writer.writeEndElement();
  }

  public String localName() {
    return name.getLocalPart();
  }

  /** Returns the value of an unqualified attribute or null if absent. */
  public String attribute(String localName) {
    return attributes.get(new QName(localName));
  }

  /**
   * Select direct children by local name across all namespaces. Check {@link #name()} for the URI.
   */
  public List<XmlElement> children(String localName) {
    return children.stream().filter(e -> e.localName().equals(localName)).toList();
  }

  /** Return the first direct child with this local name in any namespace. */
  public Optional<XmlElement> child(String localName) {
    return children.stream().filter(e -> e.localName().equals(localName)).findFirst();
  }

  // A vendor-defined component can contain standard device metadata. Its own namespace
  // need not be the namespace of its Description, Source or other MTConnect child.
  Optional<XmlElement> deviceChild(String localName) {
    return children.stream()
        .filter(e -> e.localName().equals(localName))
        .filter(e -> MtConnectXml.isNamespace(e.name.getNamespaceURI(), "MTConnectDevices"))
        .findFirst();
  }

  boolean flag(String localName) {
    String value = attribute(localName);
    return "true".equals(value) || "1".equals(value);
  }

  // A vendor element named e.g. "Header" must not mask an MTConnect header.
  Optional<XmlElement> standardChild(String namespace, String localName) {
    QName expected = new QName(namespace, localName);
    return children.stream().filter(e -> e.name.equals(expected)).findFirst();
  }

  String required(String attribute) throws MtConnectParseException {
    String value = attribute(attribute);
    if (value == null || value.isBlank()) {
      throw new MtConnectParseException("Missing " + attribute + " on " + name);
    }
    return value;
  }
}
