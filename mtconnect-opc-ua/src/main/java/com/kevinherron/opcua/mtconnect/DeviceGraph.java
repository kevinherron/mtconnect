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
import java.util.function.Function;
import java.util.stream.Collectors;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;

/** Probe declarations and observation lookup live for the same model generation. */
final class DeviceGraph {
  private record Key(String uuid, String id) {}

  private final Map<Key, Reading> readings = new HashMap<>();
  private final Nodes nodes;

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

  private void retireConditions() {
    readings.values().forEach(Reading::retireConditions);
  }

  void resolveAssetTypes(AssetInventory assets) {
    readings.values().forEach(reading -> reading.resolveAssetType(assets));
  }

  void disconnected() {
    readings.values().forEach(Reading::disconnected);
  }

  void apply(Streams streams, boolean snapshot) {
    registerNamespaces(streams.element());
    if (snapshot) {
      readings.values().forEach(Reading::beginSnapshot);
    }
    for (var observation : streams.observations()) {
      var reading = readings.get(new Key(observation.deviceUuid(), observation.dataItemId()));
      if (reading != null) {
        reading.accept(observation, snapshot);
      }
    }
    if (snapshot) {
      Instant created = streams.header().creationTime();
      Instant time = created == null ? Instant.now() : created;
      readings.values().forEach(reading -> reading.endSnapshot(time));
    }
  }

  private void registerNamespaces(XmlElement element) {
    element.namespaces().values().stream()
        .filter(
            uri ->
                !uri.isBlank()
                    && !uri.startsWith("urn:mtconnect.org:MTConnect")
                    && !uri.startsWith("urn:mtconnect.com:MTConnect")
                    && !uri.startsWith("http://www.w3.org/"))
        .forEach(nodes.model::vendorIndex);
  }

  private static <T> Map<String, Long> frequency(List<T> values, Function<T, String> name) {
    return values.stream().collect(Collectors.groupingBy(name, Collectors.counting()));
  }

  private final class DeviceBuilder {
    final String uuid;
    final String base;
    final String deviceName;
    final Map<String, NodeId> ids = new HashMap<>();
    final Map<String, XmlElement> compositions = new HashMap<>();
    final List<Runnable> references = new ArrayList<>();

    DeviceBuilder(String path, Component device) {
      uuid = Objects.requireNonNullElse(device.uuid(), device.id());
      deviceName = Objects.requireNonNullElse(device.name(), uuid);
      base = path + "/device/" + segment(uuid);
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

      if (!component.compositions().isEmpty()) {
        var container = nodes.folder(id, path + "/compositions", nodes.model.name("Compositions"));
        var counts = frequency(component.compositions(), c -> c.attribute("type"));
        for (var c : component.compositions()) {
          String key = c.attribute("id");
          String label =
              Names.disambiguate(
                  Names.pascal(c.attribute("type")), c, counts.get(c.attribute("type")) > 1);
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

      var names = frequency(component.dataItems(), d -> Names.item(d, compositions));
      for (var item : component.dataItems()) {
        String stem = Names.item(item, compositions);
        String label = Names.disambiguate(stem, item.element(), names.get(stem) > 1);
        var reading =
            new Reading(
                nodes, base + "/item/" + segment(item.id()), label, item, hierarchy, deviceName);
        readings.put(new Key(uuid, item.id()), reading);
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

      if (!component.components().isEmpty()) {
        var children = nodes.folder(id, path + "/components", nodes.model.name("Components"));
        var counts = frequency(component.components(), Component::type);
        for (var child : component.components()) {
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
