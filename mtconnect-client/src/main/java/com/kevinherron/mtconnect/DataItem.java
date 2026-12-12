package com.kevinherron.mtconnect;

import java.util.Optional;

/** A data item declaration. Open vocabularies keep vendor prefixes and future values. */
public record DataItem(XmlElement element) {
  public String id() {
    return element.attribute("id");
  }

  public String name() {
    return element.attribute("name");
  }

  public String type() {
    return element.attribute("type");
  }

  public String subType() {
    return element.attribute("subType");
  }

  public String category() {
    return element.attribute("category");
  }

  public String units() {
    return element.attribute("units");
  }

  public String representation() {
    String representation = element.attribute("representation");
    return representation == null ? "VALUE" : representation;
  }

  /** Prior to 1.5 DISCRETE was a representation. */
  public boolean discrete() {
    return element.flag("discrete") || "DISCRETE".equals(representation());
  }

  public Optional<XmlElement> source() {
    return element.deviceChild("Source");
  }

  public Optional<XmlElement> constraints() {
    return element.deviceChild("Constraints");
  }

  public Optional<XmlElement> definition() {
    return element.deviceChild("Definition");
  }
}
