package com.kevinherron.mtconnect;

/** A single response. The namespace version and agent software version are independent. */
public sealed interface MtConnectDocument permits Devices, Streams, Assets, Errors {
  Header header();

  XmlElement element();

  /** Returns the schema version in the namespace URI, or the empty string for unqualified XML. */
  default String schemaVersion() {
    String namespace = element().name().getNamespaceURI();
    return namespace.substring(namespace.lastIndexOf(':') + 1);
  }
}
