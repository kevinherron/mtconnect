package com.kevinherron.mtconnect;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** A Device, Agent, standard component or vendor-defined component in the probe hierarchy. */
public record Component(
    XmlElement element,
    List<Component> components,
    List<DataItem> dataItems,
    List<XmlElement> compositions,
    List<XmlElement> references) {
  public Component {
    components = List.copyOf(components);
    dataItems = List.copyOf(dataItems);
    compositions = List.copyOf(compositions);
    references = List.copyOf(references);
  }

  public String type() {
    return element.localName();
  }

  public String id() {
    return element.attribute("id");
  }

  public String name() {
    return element.attribute("name");
  }

  public String uuid() {
    return element.attribute("uuid");
  }

  public Optional<XmlElement> description() {
    return element.deviceChild("Description");
  }

  public Optional<XmlElement> configuration() {
    return element.deviceChild("Configuration");
  }

  /** Preorder traversal, including this component. */
  public Stream<Component> walk() {
    return Stream.concat(Stream.of(this), components.stream().flatMap(Component::walk));
  }
}
