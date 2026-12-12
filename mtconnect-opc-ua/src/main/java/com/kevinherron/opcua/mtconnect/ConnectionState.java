package com.kevinherron.opcua.mtconnect;

/** State of the observation reader. The optional asset service has independent diagnostics. */
public enum ConnectionState {
  CONNECTING,
  CONNECTED,
  DISCONNECTED,
  STOPPED
}
