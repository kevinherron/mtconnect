package com.kevinherron.mtconnect;

import java.util.List;

/** An MTConnectError response, including the original single-Error form. */
public record Errors(Header header, List<Problem> errors, XmlElement element)
    implements MtConnectDocument {
  public Errors {
    errors = List.copyOf(errors);
  }

  public record Problem(String code, String message) {}
}
