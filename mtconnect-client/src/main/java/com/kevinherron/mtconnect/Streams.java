package com.kevinherron.mtconnect;

import java.util.List;

/** A current snapshot or sample window. Observations are sorted by ascending sequence. */
public record Streams(Header header, List<Observation> observations, XmlElement element)
    implements MtConnectDocument {
  public Streams {
    observations = List.copyOf(observations);
  }
}
