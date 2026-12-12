package com.kevinherron.mtconnect;

import java.io.IOException;

/**
 * Pull-based, single-reader current or sample stream. Always close it, including on early return.
 */
public interface ResponseStream extends AutoCloseable {
  /**
   * Blocks for the next complete part. An empty Streams response is a heartbeat. Premature end and
   * the final MIME boundary both signal EOFException.
   */
  Streams read() throws IOException;

  /** Cancels a pending read. May be called from another thread. */
  @Override
  void close();
}
