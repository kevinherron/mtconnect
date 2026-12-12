package com.kevinherron.mtconnect;

/** Closing a subscription cancels its outstanding work and leaves the owning client usable. */
public interface AgentSubscription extends AutoCloseable {
  @Override
  void close();
}
