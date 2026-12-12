package com.kevinherron.opcua.mtconnect;

import static com.kevinherron.opcua.mtconnect.Nodes.segment;

import com.kevinherron.mtconnect.Asset;
import com.kevinherron.mtconnect.Assets;
import java.util.HashMap;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

/** The companion defines the lifecycle events. The browsable inventory is a local extension. */
final class AssetInventory {
  private record Entry(Asset asset, Nodes nodes, UaVariableNode xml) {}

  private final Map<String, Entry> entries = new HashMap<>();
  private final Nodes agent;
  private final String path;

  AssetInventory(Nodes agent, String path) {
    this.agent = agent;
    this.path = path;
  }

  int size() {
    return entries.size();
  }

  String typeOf(String id) {
    Entry entry = entries.get(id);
    if (entry == null || !entry.xml.getValue().statusCode().isGood()) {
      return null;
    }
    return entry.asset.type();
  }

  void update(Assets response) {
    // Never infer removals from a truncated page.
    Long count = response.header().assetCount();
    if (count != null && count > response.assets().size()) {
      throw new IllegalArgumentException(
          "Incomplete inventory: agent reports "
              + count
              + " assets but returned "
              + response.assets().size());
    }

    var next = new HashMap<String, Entry>();
    for (Asset asset : response.assets()) {
      if (asset.removed()) {
        continue;
      }
      Entry before = entries.get(asset.id());
      boolean unchanged =
          before != null
              && before.asset.equals(asset)
              && before.xml.getValue().statusCode().isGood();
      if (next.put(asset.id(), unchanged ? before : create(asset)) != null) {
        throw new IllegalArgumentException("Duplicate asset ID: " + asset.id());
      }
    }

    next.forEach(
        (id, entry) -> {
          Entry previous = entries.get(id);
          if (entry != previous) {
            entry.nodes.install(previous == null ? null : previous.nodes);
          }
        });
    entries.forEach(
        (id, entry) -> {
          if (!next.containsKey(id)) {
            entry.nodes.remove();
          }
        });
    entries.clear();
    entries.putAll(next);
  }

  private Entry create(Asset asset) {
    var nodes = agent.newGroup();
    var node =
        nodes.folder(
            agent.id(path + "/assets"),
            path + "/asset/" + segment(asset.id()),
            agent.local(asset.type() + "[" + asset.id() + "]"));
    nodes.property(node, nodes.local("AssetId"), NodeIds.String, asset.id());
    nodes.property(node, nodes.local("AssetType"), NodeIds.String, asset.type());
    if (asset.deviceUuid() != null) {
      nodes.property(node, nodes.local("DeviceUuid"), NodeIds.String, asset.deviceUuid());
      NodeId device = nodes.id(path + "/device/" + segment(asset.deviceUuid()));
      if (agent.getNodeManager().containsNode(device)) {
        nodes.link(device, nodes.model.id("HasMTReference"), node.getNodeId());
      }
    }
    if (asset.hash() != null) {
      nodes.property(node, nodes.local("Hash"), NodeIds.String, asset.hash());
    }
    var xml = nodes.property(node, nodes.local("Xml"), NodeIds.String, null);
    xml.setValue(
        new DataValue(
            new Variant(asset.element().toXml()),
            StatusCode.GOOD,
            new DateTime(asset.timestamp())));
    return new Entry(asset, nodes, xml);
  }

  void disconnected() {
    entries
        .values()
        .forEach(entry -> entry.xml.setValue(new DataValue(StatusCodes.Bad_NoCommunication)));
  }

  void clear() {
    entries.values().forEach(entry -> entry.nodes.remove());
    entries.clear();
  }
}
