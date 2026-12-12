package com.kevinherron.mtconnect;

import java.io.IOException;

/** An unsafe, malformed, oversized or structurally inconsistent agent response. */
public final class MtConnectParseException extends IOException {
  public MtConnectParseException(String message) {
    super(message);
  }

  public MtConnectParseException(String message, Throwable cause) {
    super(message, cause);
  }
}
