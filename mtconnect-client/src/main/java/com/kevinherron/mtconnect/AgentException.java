package com.kevinherron.mtconnect;

import java.io.IOException;

/**
 * An MTConnectError (even on HTTP 200) or an unexpected HTTP status. If an error response cannot be
 * decoded, {@link #getCause()} holds the decoding failure.
 */
public final class AgentException extends IOException {
  private final int status;
  private final Errors errors;

  AgentException(int status, Errors errors, IOException cause) {
    super("HTTP " + status + (errors == null ? "" : " " + errors.errors()), cause);
    this.status = status;
    this.errors = errors;
  }

  public int statusCode() {
    return status;
  }

  /** The decoded MTConnectError document, or null if the response did not supply one. */
  public Errors errors() {
    return errors;
  }
}
