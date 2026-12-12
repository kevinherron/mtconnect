package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;

import com.kevinherron.mtconnect.Devices;
import com.kevinherron.mtconnect.Streams;
import java.math.BigInteger;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

/** Local diagnostics. A successful stream read says nothing about asset service availability. */
final class AgentStatus {
  private static final DataValue BAD_NO_COMMUNICATION =
      new DataValue(StatusCodes.Bad_NoCommunication);
  private static final DataValue BAD_WAITING_FOR_INITIAL_DATA =
      new DataValue(StatusCodes.Bad_WaitingForInitialData);

  private final UaVariableNode connected;
  private final UaVariableNode schemaVersion;
  private final UaVariableNode instanceId;
  private final UaVariableNode nextSequence;
  private final UaVariableNode lastContact;
  private final UaVariableNode assetCount;
  private BigInteger lastNextSequence;
  private boolean nextSequenceGood;
  private int lastAssetCount;
  private boolean assetCountGood;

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
    BigInteger next = streams.header().nextSequence();
    if (!nextSequenceGood || !next.equals(lastNextSequence)) {
      nextSequence.setValue(new DataValue(new Variant(ulong(next))));
      lastNextSequence = next;
      nextSequenceGood = true;
    }
    lastContact.setValue(new DataValue(new Variant(DateTime.now())));
  }

  void disconnected() {
    // Keep the last session identity and time visible while the agent is offline.
    connected.setValue(new DataValue(new Variant(false)));
    nextSequence.setValue(BAD_NO_COMMUNICATION);
    nextSequenceGood = false;
    inventoryUnavailable();
  }

  void inventoryUpdated(int count) {
    if (!assetCountGood || count != lastAssetCount) {
      assetCount.setValue(new DataValue(new Variant(uint(count))));
      lastAssetCount = count;
      assetCountGood = true;
    }
  }

  void inventoryPending() {
    assetCount.setValue(BAD_WAITING_FOR_INITIAL_DATA);
    assetCountGood = false;
  }

  void inventoryUnavailable() {
    assetCount.setValue(BAD_NO_COMMUNICATION);
    assetCountGood = false;
  }
}
