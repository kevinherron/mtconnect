package com.kevinherron.mtconnect;

import java.io.IOException;

/**
 * Callbacks are serial per subscription and may run on different workers. An IOException requests a
 * fresh synchronization. Callbacks apply backpressure and should return promptly. An unchecked
 * exception terminates the subscription.
 */
public interface AgentListener {
  /** Called at each synchronization, even if the device model is unchanged. */
  default void onModel(Devices devices) throws IOException {}

  /** Replace previously held observation state with this snapshot before processing samples. */
  default void onCurrent(Streams current) throws IOException {}

  /** Apply the next window in sequence order. A heartbeat has an empty observation list. */
  default void onSample(Streams sample) throws IOException {}

  /** Called before retry on loss of continuity or a failed synchronization. */
  default void onFailure(IOException cause) {}
}
