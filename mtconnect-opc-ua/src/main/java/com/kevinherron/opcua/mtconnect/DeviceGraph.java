package com.kevinherron.opcua.mtconnect;

import static com.kevinherron.opcua.mtconnect.Nodes.segment;

import com.kevinherron.mtconnect.Component;
import com.kevinherron.mtconnect.Devices;
import com.kevinherron.mtconnect.Streams;
import com.kevinherron.mtconnect.XmlElement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;

/** Probe declarations and observation lookup live for the same model generation. */
final class DeviceGraph {
  private final Map<String, Map<String, Reading>> readingsByDevice = new HashMap<>();
  private final List<Reading> allReadings = new ArrayList<>();
  private final List<Reading> assetReadings = new ArrayList<>();
  private final Nodes nodes;
  private Map<String, String> lastNamespaces;

  DeviceGraph(Nodes nodes, String path, Devices devices) {
    this.nodes = nodes;
    registerNamespaces(devices.element());
    for (var device : devices.devices()) {
      var builder = new DeviceBuilder(path, device);
      builder.component(device, nodes.id(path), List.of(), false);
      builder.resolveReferences();
    }
  }

  void install(DeviceGraph previous) {
    if (previous != null) {
      previous.retireConditions();
    }
    nodes.install(previous == null ? null : previous.nodes);
  }

  void remove() {
    retireConditions();
    nodes.remove();
  }

  void release() {
    readingsByDevice.clear();
    allReadings.clear();
    assetReadings.clear();
    lastNamespaces = null;
    nodes.release();
  }

  private void retireConditions() {
    for (int i = 0, size = allReadings.size(); i < size; i++) {
      allReadings.get(i).retireConditions();
    }
  }

  void resolveAssetTypes(AssetInventory assets) {
    for (int i = 0, size = assetReadings.size(); i < size; i++) {
      assetReadings.get(i).resolveAssetType(assets);
    }
  }

  void disconnected() {
    for (int i = 0, size = allReadings.size(); i < size; i++) {
      allReadings.get(i).disconnected();
    }
  }

  boolean apply(Streams streams, boolean snapshot) {
    registerNamespaces(streams.element());
    if (snapshot) {
      for (int i = 0, size = allReadings.size(); i < size; i++) {
        allReadings.get(i).beginSnapshot();
      }
    }
    boolean sawAsset = false;
    DateTime serverTime = DateTime.now();
    String lastDeviceUuid = null;
    Map<String, Reading> lastDeviceReadings = null;
    var observations = streams.observations();
    for (int i = 0, size = observations.size(); i < size; i++) {
      var observation = observations.get(i);
      if (!sawAsset && observation.assetId() != null) {
        sawAsset = true;
      }
      String deviceUuid = observation.deviceUuid();
      Map<String, Reading> deviceReadings;
      if (deviceUuid != null
          && (deviceUuid == lastDeviceUuid || deviceUuid.equals(lastDeviceUuid))) {
        deviceReadings = lastDeviceReadings;
      } else {
        deviceReadings = readingsByDevice.get(deviceUuid);
        lastDeviceUuid = deviceUuid;
        lastDeviceReadings = deviceReadings;
      }
      if (deviceReadings != null) {
        var reading = deviceReadings.get(observation.dataItemId());
        if (reading != null) {
          reading.accept(observation, snapshot, serverTime);
        }
      }
    }
    if (snapshot) {
      Instant created = streams.header().creationTime();
      Instant time = created == null ? Instant.now() : created;
      for (int i = 0, size = allReadings.size(); i < size; i++) {
        allReadings.get(i).endSnapshot(time);
      }
    }
    return sawAsset;
  }

  private void registerNamespaces(XmlElement element) {
    Map<String, String> namespaces = element.namespaces();
    if (namespaces == lastNamespaces || namespaces.equals(lastNamespaces)) {
      return;
    }
    for (String uri : namespaces.values()) {
      if (!uri.isBlank()
          && !uri.startsWith("urn:mtconnect.org:MTConnect")
          && !uri.startsWith("urn:mtconnect.com:MTConnect")
          && !uri.startsWith("http://www.w3.org/")) {
        nodes.model.vendorIndex(uri);
      }
    }
    lastNamespaces = namespaces;
  }

  private final class DeviceBuilder {
    final String uuid;
    final String base;
    final String deviceName;
    final Map<String, Reading> deviceReadings;
    final Map<String, NodeId> ids = new HashMap<>();
    final Map<String, XmlElement> compositions = new HashMap<>();
    final List<Runnable> references = new ArrayList<>();

    DeviceBuilder(String path, Component device) {
      uuid = Objects.requireNonNullElse(device.uuid(), device.id());
      deviceName = Objects.requireNonNullElse(device.name(), uuid);
      base = path + "/device/" + segment(uuid);
      deviceReadings = readingsByDevice.computeIfAbsent(uuid, ignored -> new HashMap<>());
      device
          .walk()
          .flatMap(c -> c.compositions().stream())
          .forEach(c -> compositions.put(c.attribute("id"), c));
    }

    void component(Component component, NodeId folder, List<NodeId> ancestors, boolean duplicate) {
      boolean root = ancestors.isEmpty();
      var element = component.element();
      String path = root ? base : base + "/component/" + segment(component.id());
      String type = component.type();
      String vendor = element.name().getNamespaceURI();
      if (vendor.isBlank()
          || vendor.startsWith("urn:mtconnect.org:MTConnectDevices")
          || vendor.startsWith("urn:mtconnect.com:MTConnectDevices")) {
        vendor = null;
      }
      NodeId definition =
          root
              ? nodes.model.id("MTDeviceType")
              : nodes.model.resolve(type + "Type", "MTComponentType", vendor);
      String name =
          root
              ? deviceName
              : Names.disambiguate(
                  type, element, duplicate || type.equals("Linear") || type.equals("Rotary"));
      var browseName =
          vendor == null
              ? nodes.local(name)
              : new QualifiedName(nodes.model.vendorIndex(vendor), name);
      var node = nodes.object(path, browseName, definition, true);
      NodeId id = node.getNodeId();
      ids.put(component.id(), id);
      nodes.link(folder, NodeIds.Organizes, id);
      nodes.link(
          root ? NodeIds.Server : ancestors.get(ancestors.size() - 1), NodeIds.HasNotifier, id);

      var hierarchy = new ArrayList<>(ancestors);
      hierarchy.add(id);
      var metadata = new Metadata(nodes, node);
      metadata.component(component, root);
      for (var ref : component.references()) {
        String target = ref.attribute("idRef");
        if (target == null) {
          target = ref.attribute("dataItemId");
        }
        reference(id, "HasMTReference", target);
      }

      var componentCompositions = component.compositions();
      if (!componentCompositions.isEmpty()) {
        var container = nodes.folder(id, path + "/compositions", nodes.model.name("Compositions"));
        int compositionCount = componentCompositions.size();
        String[] compositionTypes = new String[compositionCount];
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < compositionCount; i++) {
          String compositionType = componentCompositions.get(i).attribute("type");
          compositionTypes[i] = compositionType;
          counts.merge(compositionType, 1, Integer::sum);
        }
        for (int i = 0; i < compositionCount; i++) {
          var c = componentCompositions.get(i);
          String key = c.attribute("id");
          String compositionType = compositionTypes[i];
          String label =
              Names.disambiguate(Names.pascal(compositionType), c, counts.get(compositionType) > 1);
          var composition =
              nodes.object(
                  base + "/composition/" + segment(key),
                  nodes.local(label),
                  nodes.model.id("MTCompositionType"),
                  false);
          ids.put(key, composition.getNodeId());
          nodes.link(container.getNodeId(), NodeIds.Organizes, composition.getNodeId());
          new Metadata(nodes, composition).composition(c);
        }
      }

      var dataItems = component.dataItems();
      int itemCount = dataItems.size();
      String[] itemNames = new String[itemCount];
      Map<String, Integer> nameCounts = new HashMap<>();
      for (int i = 0; i < itemCount; i++) {
        String stem = Names.item(dataItems.get(i), compositions);
        itemNames[i] = stem;
        nameCounts.merge(stem, 1, Integer::sum);
      }
      for (int i = 0; i < itemCount; i++) {
        var item = dataItems.get(i);
        String stem = itemNames[i];
        String label = Names.disambiguate(stem, item.element(), nameCounts.get(stem) > 1);
        var reading =
            new Reading(
                nodes, base + "/item/" + segment(item.id()), label, item, hierarchy, deviceName);
        deviceReadings.put(item.id(), reading);
        allReadings.add(reading);
        if (reading.isAsset()) {
          assetReadings.add(reading);
        }
        NodeId itemId = reading.node.getNodeId();
        ids.put(item.id(), itemId);
        nodes.link(id, NodeIds.HasComponent, itemId);
        reference(itemId, "HasMTComposition", item.element().attribute("compositionId"));
        boolean condition = "CONDITION".equals(item.category());
        if (condition || "MESSAGE".equals(item.type())) {
          nodes.link(id, NodeIds.HasEventSource, itemId);
        }
        item.source()
            .ifPresent(
                source -> {
                  reference(itemId, "HasMTSource", source.attribute("componentId"));
                  reference(itemId, "HasMTSource", source.attribute("compositionId"));
                  reference(itemId, "HasMTSource", source.attribute("dataItemId"));
                  if (condition) {
                    references.add(
                        () -> {
                          NodeId related = ids.get(source.attribute("dataItemId"));
                          if (related != null) {
                            nodes.link(id, NodeIds.HasEventSource, related);
                            nodes.link(related, NodeIds.HasCondition, itemId);
                          }
                        });
                  }
                });
        if (condition && item.source().map(s -> s.attribute("dataItemId")).isEmpty()) {
          nodes.link(id, NodeIds.HasCondition, itemId);
        }
      }

      var childComponents = component.components();
      if (!childComponents.isEmpty()) {
        var children = nodes.folder(id, path + "/components", nodes.model.name("Components"));
        Map<String, Integer> counts = new HashMap<>();
        for (var child : childComponents) {
          counts.merge(child.type(), 1, Integer::sum);
        }
        for (var child : childComponents) {
          component(child, children.getNodeId(), hierarchy, counts.get(child.type()) > 1);
        }
      }
    }

    void reference(NodeId source, String type, String target) {
      if (target != null) {
        references.add(
            () -> {
              NodeId resolved = ids.get(target);
              if (resolved != null) {
                nodes.link(source, nodes.model.id(type), resolved);
              }
            });
      }
    }

    void resolveReferences() {
      references.forEach(Runnable::run);
    }
  }
}
