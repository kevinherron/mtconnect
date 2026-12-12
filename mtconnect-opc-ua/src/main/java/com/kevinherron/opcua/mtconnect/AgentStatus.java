package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;

import com.kevinherron.mtconnect.Devices;
import com.kevinherron.mtconnect.Streams;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

/** Local diagnostics. A successful stream read says nothing about asset service availability. */
final class AgentStatus {
  private final UaVariableNode connected;
  private final UaVariableNode schemaVersion;
  private final UaVariableNode instanceId;
  private final UaVariableNode nextSequence;
  private final UaVariableNode lastContact;
  private final UaVariableNode assetCount;

  AgentStatus(Nodes nodes, UaNode folder) {
    connected = nodes.property(folder, nodes.local("Connected"), NodeIds.Boolean, false);
    schemaVersion = nodes.property(folder, nodes.local("SchemaVersion"), NodeIds.String, null);
    instanceId = nodes.property(folder, nodes.local("InstanceId"), NodeIds.UInt64, null);
    nextSequence = nodes.property(folder, nodes.local("NextSequence"), NodeIds.UInt64, null);
    lastContact = nodes.property(folder, nodes.local("LastContact"), NodeIds.UtcTime, null);
    assetCount = nodes.property(folder, nodes.local("AssetCount"), NodeIds.UInt32, null);
  }

  void synchronizedWith(Devices probe) {
    schemaVersion.setValue(new DataValue(new Variant(probe.schemaVersion())));
    instanceId.setValue(new DataValue(new Variant(ulong(probe.header().instanceId()))));
    connected.setValue(new DataValue(new Variant(true)));
  }

  void received(Streams streams) {
    nextSequence.setValue(new DataValue(new Variant(ulong(streams.header().nextSequence()))));
    lastContact.setValue(new DataValue(new Variant(DateTime.now())));
  }

  void disconnected() {
    // Keep the last session identity and time visible while the agent is offline.
    connected.setValue(new DataValue(new Variant(false)));
    nextSequence.setValue(new DataValue(StatusCodes.Bad_NoCommunication));
    inventoryUnavailable();
  }

  void inventoryUpdated(int count) {
    assetCount.setValue(new DataValue(new Variant(uint(count))));
  }

  void inventoryPending() {
    assetCount.setValue(new DataValue(StatusCodes.Bad_WaitingForInitialData));
  }

  void inventoryUnavailable() {
    assetCount.setValue(new DataValue(StatusCodes.Bad_NoCommunication));
  }
}
