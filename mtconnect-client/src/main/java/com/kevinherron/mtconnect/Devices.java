package com.kevinherron.mtconnect;

import java.util.List;

/** Probe response. Includes the Agent device when published. */
public record Devices(Header header, List<Component> devices, XmlElement element)
    implements MtConnectDocument {
  public Devices {
    devices = List.copyOf(devices);
  }
}
