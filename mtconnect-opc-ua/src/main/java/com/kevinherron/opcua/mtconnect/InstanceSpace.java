package com.kevinherron.opcua.mtconnect;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.EventItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;

final class InstanceSpace extends ManagedNamespaceWithLifecycle {
  private static final int MAX_CACHED_NAMES = 4096;
  final ConditionRefresh refresh;
  private final SubscriptionModel sampling;
  // SubscriptionModel applies callbacks asynchronously. A replacement server needs the current
  // registrations, including items still queued for creation or deletion and zero-rate items.
  private final Set<DataItem> dataItems = ConcurrentHashMap.newKeySet();
  private final Map<NodeId, Set<DataItem>> changes = new ConcurrentHashMap<>();
  private final Set<EventItem> eventItems = ConcurrentHashMap.newKeySet();
  private final Map<String, QualifiedName> localNames = new ConcurrentHashMap<>();
  private final Map<String, LocalizedText> englishLabels = new ConcurrentHashMap<>();

  InstanceSpace(OpcUaServer server) {
    super(server, MtConnectBinding.NAMESPACE_URI);

    refresh = new ConditionRefresh(server);
    getLifecycleManager().addShutdownTask(refresh::close);
    sampling = new SubscriptionModel(server, this);
    getLifecycleManager().addLifecycle(sampling);
    getLifecycleManager().addShutdownTask(dataItems::clear);
    getLifecycleManager().addShutdownTask(eventItems::clear);
    getLifecycleManager().addShutdownTask(changes::clear);
    getLifecycleManager().addShutdownTask(localNames::clear);
    getLifecycleManager().addShutdownTask(englishLabels::clear);
  }

  QualifiedName localName(String text) {
    QualifiedName cached = localNames.get(text);
    if (cached != null) {
      return cached;
    }
    QualifiedName created = new QualifiedName(getNamespaceIndex(), text);
    if (localNames.size() < MAX_CACHED_NAMES) {
      QualifiedName existing = localNames.putIfAbsent(text, created);
      if (existing != null) {
        return existing;
      }
    }
    return created;
  }

  LocalizedText english(String text) {
    LocalizedText cached = englishLabels.get(text);
    if (cached != null) {
      return cached;
    }
    LocalizedText created = LocalizedText.english(text);
    if (englishLabels.size() < MAX_CACHED_NAMES) {
      LocalizedText existing = englishLabels.putIfAbsent(text, created);
      if (existing != null) {
        return existing;
      }
    }
    return created;
  }

  boolean hasZeroIntervalItems() {
    return !changes.isEmpty();
  }

  boolean hasZeroIntervalItems(NodeId id) {
    return changes.containsKey(id);
  }

  List<DataItem> dataItems() {
    return List.copyOf(dataItems);
  }

  List<EventItem> eventItems() {
    return List.copyOf(eventItems);
  }

  @Override
  public void onDataItemsCreated(List<DataItem> items) {
    dataItems.addAll(items);
    var periodic = new ArrayList<DataItem>();
    for (DataItem item : items) {
      if (byException(item)) {
        var id = item.getReadValueId().getNodeId();
        changes.compute(
            id,
            (key, registered) -> {
              if (registered == null) {
                registered = ConcurrentHashMap.newKeySet();
              }
              registered.add(item);
              return registered;
            });
        sample(item);
      } else {
        periodic.add(item);
      }
    }
    if (!periodic.isEmpty()) {
      sampling.onDataItemsCreated(periodic);
    }
  }

  @Override
  public void onDataItemsModified(List<DataItem> items) {
    // The sampling interval may have changed between periodic and exception-based.
    onDataItemsDeleted(items);
    onDataItemsCreated(items);
  }

  @Override
  public void onDataItemsDeleted(List<DataItem> items) {
    for (DataItem item : items) {
      dataItems.remove(item);
      changes.computeIfPresent(
          item.getReadValueId().getNodeId(),
          (key, registered) -> {
            registered.remove(item);
            return registered.isEmpty() ? null : registered;
          });
    }
    sampling.onDataItemsDeleted(items);
  }

  @Override
  public void onMonitoringModeChanged(List<MonitoredItem> items) {
    sampling.onMonitoringModeChanged(items);
    for (MonitoredItem monitored : items) {
      if (monitored instanceof DataItem item && byException(item)) {
        sample(item);
      }
    }
  }

  private boolean byException(DataItem item) {
    return item.getSamplingInterval() == 0
        && AttributeId.Value.isEqual(item.getReadValueId().getAttributeId());
  }

  // Periodic sampling would collapse a complete MTConnect time series into its last point.
  // A fresh read honors the session, filters, index range and any changes in model generation.
  void changed(NodeId id) {
    var items = changes.get(id);
    if (items != null) {
      items.forEach(this::sample);
    }
  }

  void resampleZeroIntervalItems() {
    changes.values().forEach(items -> items.forEach(this::sample));
  }

  private void sample(DataItem item) {
    if (!item.isSamplingEnabled()) {
      return;
    }
    var context = new ReadContext(getServer(), item.getSession());
    var values = read(context, 0d, TimestampsToReturn.Both, List.of(item.getReadValueId()));
    item.setValue(DataValue.derivedValue(values.get(0), item.getTimestampsToReturn()));
  }

  @Override
  public void onEventItemsCreated(List<EventItem> items) {
    eventItems.addAll(items);
  }

  @Override
  public void onEventItemsDeleted(List<EventItem> items) {
    items.forEach(eventItems::remove);
  }

  void publish(BaseEventTypeNode event, ConditionRefresh.Notification notification) {
    // Milo routes Server subscriptions through its notifier. For individual components
    // only deliver events originating in the monitored subtree.
    if (notification.options().allowEvents().test(Optional.empty())) {
      getServer().getEventNotifier().fire(event);
    }
    for (EventItem item : eventItems) {
      if (item.isSamplingEnabled()
          && notification.ancestors().contains(item.getReadValueId().getNodeId())
          && notification.allowed(item)) {
        item.onEvent(event);
      }
    }
  }
}
