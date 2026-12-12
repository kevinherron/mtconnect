package com.kevinherron.opcua.mtconnect;

import static com.kevinherron.opcua.mtconnect.Nodes.segment;

import com.kevinherron.mtconnect.Asset;
import com.kevinherron.mtconnect.Assets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

/** The companion defines the lifecycle events. The browsable inventory is a local extension. */
final class AssetInventory {
  private static final int MAX_FIELDS = 100_000;

  private record Entry(
      Asset asset,
      String archetype,
      Nodes nodes,
      UaVariableNode xml,
      int fields,
      boolean inventoryLimited) {
    boolean matches(Asset next, String target) {
      return xml.getValue().statusCode().isGood()
          && asset.equals(next)
          && Objects.equals(archetype, target);
    }
  }

  private final Map<String, Entry> entries = new HashMap<>();
  private final Nodes agent;
  private final String path;
  private final int fieldLimit;

  AssetInventory(Nodes agent, String path) {
    this(agent, path, MAX_FIELDS);
  }

  AssetInventory(Nodes agent, String path, int fieldLimit) {
    this.fieldLimit = fieldLimit;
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
    update(response, Integer.MAX_VALUE);
  }

  void update(Assets response, int requested) {
    // Never infer removals from a truncated page. Validate identity before publishing any values.
    Long count = response.header().assetCount();
    if (count != null && count > response.assets().size()) {
      throw new IllegalArgumentException(
          "Incomplete inventory: agent reports "
              + count
              + " assets but returned "
              + response.assets().size());
    }
    var active = new TreeMap<String, Asset>();
    for (Asset asset : response.assets()) {
      if (!asset.removed() && active.put(asset.id(), asset) != null) {
        throw new IllegalArgumentException("Duplicate asset ID: " + asset.id());
      }
    }

    if (count == null
        && response.assets().size() >= requested
        && !active.keySet().containsAll(entries.keySet())) {
      throw new IllegalArgumentException("Full inventory page without an asset count");
    }

    // Reserve unchanged entries first. Allocate the remainder by ID, independent of XML order.
    String namespace = response.element().name().getNamespaceURI();
    var next = new HashMap<String, Entry>();
    int available = fieldLimit;
    for (Asset asset : active.values()) {
      Entry before = entries.get(asset.id());
      if (before != null
          && !before.inventoryLimited
          && before.matches(asset, archetype(asset, namespace, active))) {
        next.put(asset.id(), before);
        available -= before.fields;
      }
    }

    var changes = new ArrayList<Runnable>();
    for (Asset asset : active.values()) {
      if (next.containsKey(asset.id())) {
        continue;
      }
      Entry before = entries.get(asset.id());
      String target = archetype(asset, namespace, active);
      if (before != null
          && before.inventoryLimited
          && before.fields == available
          && before.matches(asset, target)) {
        next.put(asset.id(), before);
        available -= before.fields;
        continue;
      }
      var nodes = agent.newGroup();
      var graph =
          new AssetGraph(
              nodes, before == null ? null : before.nodes, namespace, asset, changes, available);
      String root = path + "/asset/" + segment(asset.id());
      var xml = graph.build(asset, root, agent.id(path + "/assets"));
      if (asset.deviceUuid() != null) {
        var device = nodes.id(path + "/device/" + segment(asset.deviceUuid()));
        if (agent.getNodeManager().containsNode(device)) {
          nodes.link(device, nodes.model.id("HasMTReference"), nodes.id(root));
        }
      }
      if (target != null) {
        nodes.link(
            nodes.id(root),
            nodes.model.id("HasMTReference"),
            nodes.id(path + "/asset/" + segment(target)));
      }
      next.put(
          asset.id(), new Entry(asset, target, nodes, xml, graph.size(), graph.inventoryLimited()));
      available -= graph.size();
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
    changes.forEach(Runnable::run);
    entries.clear();
    entries.putAll(next);
  }

  private static String archetype(Asset asset, String namespace, Map<String, Asset> active) {
    if (asset.type().equals("CuttingTool")
        && namespace.equals(asset.element().name().getNamespaceURI())) {
      for (var ref : Metadata.elements(asset.element(), "CuttingToolArchetypeReference")) {
        // A source URL may refer to a different inventory. Never infer identity from toolId.
        if (ref.attribute("source") == null || ref.attribute("source").isBlank()) {
          Asset target = active.get(ref.text().strip());
          if (target != null
              && target.type().equals("CuttingToolArchetype")
              && namespace.equals(target.element().name().getNamespaceURI())) {
            return target.id();
          }
        }
      }
    }
    return null;
  }

  void disconnected() {
    var status = new StatusCode(StatusCodes.Bad_NoCommunication);
    for (Entry entry : entries.values()) {
      if (entry.xml.getValue().statusCode().equals(status)) {
        continue;
      }
      String root = path + "/asset/" + segment(entry.asset.id()) + "/property/";
      var id = agent.id(root + "AssetId");
      var type = agent.id(root + "AssetType");
      entry.nodes.forEachVariable(
          variable -> {
            if (variable.getNodeId().equals(id) || variable.getNodeId().equals(type)) {
              return;
            }
            var time = variable.getValue().sourceTime();
            variable.setValue(new DataValue(Variant.NULL_VALUE, status, time, DateTime.now()));
          });
    }
  }

  void clear() {
    entries.values().forEach(entry -> entry.nodes.remove());
    entries.clear();
  }
}
