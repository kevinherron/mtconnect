package com.kevinherron.mtconnect;

import java.util.List;

/** Selected assets in the agent's response order, including removed assets when requested. */
public record Assets(Header header, List<Asset> assets, XmlElement element)
    implements MtConnectDocument {
  public Assets {
    assets = List.copyOf(assets);
  }
}
