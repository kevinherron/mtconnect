package com.kevinherron.mtconnect;

import java.io.IOException;

/**
 * A restart, model revision or loss of buffered observations requires a fresh probe and snapshot.
 */
public final class ContinuityException extends IOException {
  public ContinuityException(String message) {
    super(message);
  }
}
