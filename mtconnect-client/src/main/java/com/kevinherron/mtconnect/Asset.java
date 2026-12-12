package com.kevinherron.mtconnect;

import java.time.Instant;

/**
 * Asset envelope shared across all asset types. The element holds the complete type-specific data.
 */
public record Asset(String id, Instant timestamp, XmlElement element) {
  public String type() {
    return element.localName();
  }

  public String deviceUuid() {
    return element.attribute("deviceUuid");
  }

  public boolean removed() {
    return element.flag("removed");
  }

  public String hash() {
    return element.attribute("hash");
  }
}
