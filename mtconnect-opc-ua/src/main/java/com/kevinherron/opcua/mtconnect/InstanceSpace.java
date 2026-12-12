package com.kevinherron.opcua.mtconnect;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.server.AttributeReader;
import org.eclipse.milo.opcua.sdk.server.ManagedNamespaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.UaNodeManager;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.EventItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class InstanceSpace extends ManagedNamespaceWithLifecycle {
  private static final Logger logger = LoggerFactory.getLogger(InstanceSpace.class);
  private static final int MAX_CACHED_NAMES = 4096;
  private static final DataValue BAD_NODE_ID_UNKNOWN = new DataValue(StatusCodes.Bad_NodeIdUnknown);

  final ScheduledExecutorService inventory;
  final EventNodes eventNodes;
  final ConditionRefresh refresh;
  private final SubscriptionModel sampling;
  private final Object subscriptionLock = new Object();
  // SubscriptionModel applies callbacks asynchronously. A replacement server needs the current
  // registrations, including items still queued for creation or deletion and Value items.
  private final Set<DataItem> dataItems = ConcurrentHashMap.newKeySet();
  private final Map<NodeId, Set<DataItem>> changes = new ConcurrentHashMap<>();
  private final Map<NodeId, Set<DataItem>> periodicByNode = new ConcurrentHashMap<>();
  private final Map<DataItem, PeriodicBucket> periodicBucketByItem = new ConcurrentHashMap<>();
  private final Map<Long, PeriodicBucket> buckets = new ConcurrentHashMap<>();
  private final Set<DataItem> nonValueItems = ConcurrentHashMap.newKeySet();
  private final Set<EventItem> eventItems = ConcurrentHashMap.newKeySet();
  private final Map<NodeId, Set<EventItem>> eventItemsByNode = new ConcurrentHashMap<>();
  private final Map<String, QualifiedName> localNames = new ConcurrentHashMap<>();
  private final Map<String, LocalizedText> englishLabels = new ConcurrentHashMap<>();
  private volatile boolean hasSubscribedItems;
  private volatile boolean hasZeroInterval;
  private volatile boolean hasPeriodic;
  private boolean closed;

  InstanceSpace(OpcUaServer server) {
    this(server, server.getScheduledExecutorService());
  }

  InstanceSpace(OpcUaServer server, ScheduledExecutorService inventory) {
    super(server, MtConnectBinding.NAMESPACE_URI);
    this.inventory = inventory;

    eventNodes = new EventNodes(server);
    refresh = new ConditionRefresh(server, eventNodes);
    getLifecycleManager().addShutdownTask(refresh::close);
    sampling = new SubscriptionModel(server, this);
    getLifecycleManager().addLifecycle(sampling);
    getLifecycleManager().addStartupTask(this::startupSampling);
    getLifecycleManager().addShutdownTask(this::shutdownSampling);
    getLifecycleManager().addShutdownTask(eventItems::clear);
    getLifecycleManager().addShutdownTask(eventItemsByNode::clear);
    getLifecycleManager().addShutdownTask(localNames::clear);
    getLifecycleManager().addShutdownTask(englishLabels::clear);
  }

  private void startupSampling() {
    synchronized (subscriptionLock) {
      closed = false;
    }
  }

  private void shutdownSampling() {
    synchronized (subscriptionLock) {
      closed = true;
      for (PeriodicBucket bucket : buckets.values()) {
        bucket.cancel();
      }
      buckets.clear();
      periodicByNode.clear();
      periodicBucketByItem.clear();
      nonValueItems.clear();
      changes.clear();
      dataItems.clear();
      hasSubscribedItems = false;
      hasZeroInterval = false;
      hasPeriodic = false;
    }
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

  boolean hasSubscribedItems() {
    return hasSubscribedItems;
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
  public List<DataValue> read(
      ReadContext context,
      Double maxAge,
      TimestampsToReturn timestamps,
      List<ReadValueId> readValueIds) {
    int size = readValueIds.size();
    var values = new ArrayList<DataValue>(size);
    UaNodeManager nodeManager = getNodeManager();
    for (int i = 0; i < size; i++) {
      ReadValueId readValueId = readValueIds.get(i);
      UaNode node = nodeManager.get(readValueId.getNodeId());
      if (node != null) {
        UInteger attributeId = readValueId.getAttributeId();
        DataValue value =
            AttributeId.Value.isEqual(attributeId)
                ? AttributeReader.readAttribute(
                    context,
                    node,
                    AttributeId.Value,
                    timestamps,
                    readValueId.getIndexRange(),
                    readValueId.getDataEncoding())
                : AttributeReader.readAttribute(
                    context,
                    node,
                    attributeId,
                    timestamps,
                    readValueId.getIndexRange(),
                    readValueId.getDataEncoding());
        values.add(value);
      } else {
        values.add(BAD_NODE_ID_UNKNOWN);
      }
    }
    return values;
  }

  @Override
  public void onDataItemsCreated(List<DataItem> items) {
    if (items.isEmpty()) {
      return;
    }

    List<DataItem> initialSamples = null;
    List<DataItem> nonValue = null;
    synchronized (subscriptionLock) {
      if (closed) {
        return;
      }
      for (int i = 0, size = items.size(); i < size; i++) {
        DataItem item = items.get(i);
        dataItems.add(item);
        if (isZeroIntervalValue(item)) {
          registerZeroInterval(item);
          if (item.isSamplingEnabled()) {
            if (initialSamples == null) {
              initialSamples = new ArrayList<>();
            }
            initialSamples.add(item);
          }
        } else if (isPeriodicValue(item)) {
          registerPeriodic(item);
          if (item.isSamplingEnabled()) {
            if (initialSamples == null) {
              initialSamples = new ArrayList<>();
            }
            initialSamples.add(item);
          }
        } else {
          nonValueItems.add(item);
          if (nonValue == null) {
            nonValue = new ArrayList<>();
          }
          nonValue.add(item);
        }
      }
      updateHasSubscribedItems();
    }

    if (initialSamples != null) {
      for (int i = 0, size = initialSamples.size(); i < size; i++) {
        sample(initialSamples.get(i));
      }
    }
    if (nonValue != null) {
      sampling.onDataItemsCreated(nonValue);
    }
  }

  @Override
  public void onDataItemsModified(List<DataItem> items) {
    if (items.isEmpty()) {
      return;
    }

    List<DataItem> sampleNow = null;
    List<DataItem> nonValueCreated = null;
    List<DataItem> nonValueModified = null;
    List<DataItem> nonValueDeleted = null;
    synchronized (subscriptionLock) {
      if (closed) {
        return;
      }
      for (int i = 0, size = items.size(); i < size; i++) {
        DataItem item = items.get(i);
        dataItems.add(item);

        boolean wasNonValue = nonValueItems.contains(item);
        PeriodicBucket oldBucket = periodicBucketByItem.get(item);

        if (isZeroIntervalValue(item)) {
          if (oldBucket != null) {
            unregisterPeriodic(item);
          }
          if (wasNonValue) {
            nonValueItems.remove(item);
            if (nonValueDeleted == null) {
              nonValueDeleted = new ArrayList<>();
            }
            nonValueDeleted.add(item);
          }
          registerZeroInterval(item);
          if (item.isSamplingEnabled()) {
            if (sampleNow == null) {
              sampleNow = new ArrayList<>();
            }
            sampleNow.add(item);
          }
        } else if (isPeriodicValue(item)) {
          unregisterZeroInterval(item);
          if (wasNonValue) {
            nonValueItems.remove(item);
            if (nonValueDeleted == null) {
              nonValueDeleted = new ArrayList<>();
            }
            nonValueDeleted.add(item);
          }
          PeriodicBucket targetBucket;
          if (oldBucket != null && oldBucket.intervalMs == bucketIntervalMs(item)) {
            targetBucket = oldBucket;
          } else {
            if (oldBucket != null) {
              unregisterPeriodic(item);
            }
            targetBucket = registerPeriodic(item);
          }
          if (item.isSamplingEnabled()) {
            targetBucket.markDirty(item);
          }
        } else {
          unregisterZeroInterval(item);
          if (oldBucket != null) {
            unregisterPeriodic(item);
          }
          if (wasNonValue) {
            if (nonValueModified == null) {
              nonValueModified = new ArrayList<>();
            }
            nonValueModified.add(item);
          } else {
            nonValueItems.add(item);
            if (nonValueCreated == null) {
              nonValueCreated = new ArrayList<>();
            }
            nonValueCreated.add(item);
          }
        }
      }
      updateHasSubscribedItems();
    }

    if (sampleNow != null) {
      for (int i = 0, size = sampleNow.size(); i < size; i++) {
        sample(sampleNow.get(i));
      }
    }
    if (nonValueDeleted != null) {
      sampling.onDataItemsDeleted(nonValueDeleted);
    }
    if (nonValueCreated != null) {
      sampling.onDataItemsCreated(nonValueCreated);
    }
    if (nonValueModified != null) {
      sampling.onDataItemsModified(nonValueModified);
    }
  }

  @Override
  public void onDataItemsDeleted(List<DataItem> items) {
    if (items.isEmpty()) {
      return;
    }

    List<DataItem> nonValue = null;
    synchronized (subscriptionLock) {
      for (int i = 0, size = items.size(); i < size; i++) {
        DataItem item = items.get(i);
        dataItems.remove(item);
        unregisterZeroInterval(item);
        unregisterPeriodic(item);
        if (nonValueItems.remove(item)) {
          if (nonValue == null) {
            nonValue = new ArrayList<>();
          }
          nonValue.add(item);
        }
      }
      updateHasSubscribedItems();
    }

    if (nonValue != null) {
      sampling.onDataItemsDeleted(nonValue);
    }
  }

  @Override
  public void onMonitoringModeChanged(List<MonitoredItem> items) {
    if (items.isEmpty()) {
      return;
    }

    List<DataItem> sampleNow = null;
    List<MonitoredItem> nonValue = null;
    synchronized (subscriptionLock) {
      for (int i = 0, size = items.size(); i < size; i++) {
        MonitoredItem monitored = items.get(i);
        if (monitored instanceof DataItem item) {
          if (nonValueItems.contains(item)) {
            if (nonValue == null) {
              nonValue = new ArrayList<>();
            }
            nonValue.add(item);
          } else if (isZeroIntervalValue(item)) {
            Set<DataItem> registered = changes.get(item.getReadValueId().getNodeId());
            if (registered != null && registered.contains(item) && item.isSamplingEnabled()) {
              if (sampleNow == null) {
                sampleNow = new ArrayList<>();
              }
              sampleNow.add(item);
            }
          } else {
            PeriodicBucket bucket = periodicBucketByItem.get(item);
            if (bucket != null) {
              bucket.dirty.remove(item);
              if (item.isSamplingEnabled()) {
                if (sampleNow == null) {
                  sampleNow = new ArrayList<>();
                }
                sampleNow.add(item);
              }
            }
          }
        }
      }
    }

    if (nonValue != null) {
      sampling.onMonitoringModeChanged(nonValue);
    }
    if (sampleNow != null) {
      for (int i = 0, size = sampleNow.size(); i < size; i++) {
        sample(sampleNow.get(i));
      }
    }
  }

  private void registerZeroInterval(DataItem item) {
    NodeId id = item.getReadValueId().getNodeId();
    changes.compute(
        id,
        (key, registered) -> {
          if (registered == null) {
            registered = ConcurrentHashMap.newKeySet();
          }
          registered.add(item);
          return registered;
        });
  }

  private void unregisterZeroInterval(DataItem item) {
    NodeId id = item.getReadValueId().getNodeId();
    changes.computeIfPresent(
        id,
        (key, registered) -> {
          registered.remove(item);
          return registered.isEmpty() ? null : registered;
        });
  }

  private PeriodicBucket registerPeriodic(DataItem item) {
    long intervalMs = bucketIntervalMs(item);
    PeriodicBucket bucket = buckets.get(intervalMs);
    if (bucket == null) {
      bucket = new PeriodicBucket(intervalMs);
      buckets.put(intervalMs, bucket);
      bucket.items.add(item);
      bucket.start();
    } else {
      bucket.items.add(item);
    }

    PeriodicBucket previous = periodicBucketByItem.put(item, bucket);
    if (previous != null && previous != bucket) {
      previous.dirty.remove(item);
      previous.items.remove(item);
      if (previous.items.isEmpty()) {
        buckets.remove(previous.intervalMs, previous);
        previous.cancel();
      }
    }

    NodeId id = item.getReadValueId().getNodeId();
    periodicByNode.compute(
        id,
        (key, registered) -> {
          if (registered == null) {
            registered = ConcurrentHashMap.newKeySet();
          }
          registered.add(item);
          return registered;
        });
    return bucket;
  }

  private void unregisterPeriodic(DataItem item) {
    PeriodicBucket bucket = periodicBucketByItem.remove(item);
    if (bucket == null) {
      return;
    }

    NodeId id = item.getReadValueId().getNodeId();
    periodicByNode.computeIfPresent(
        id,
        (key, registered) -> {
          registered.remove(item);
          return registered.isEmpty() ? null : registered;
        });

    bucket.dirty.remove(item);
    bucket.items.remove(item);
    if (bucket.items.isEmpty()) {
      buckets.remove(bucket.intervalMs, bucket);
      bucket.cancel();
    }
  }

  private void updateHasSubscribedItems() {
    boolean zero = !changes.isEmpty();
    boolean periodic = !periodicByNode.isEmpty();
    hasZeroInterval = zero;
    hasPeriodic = periodic;
    hasSubscribedItems = zero || periodic;
  }

  private static boolean isValueAttribute(DataItem item) {
    return AttributeId.Value.isEqual(item.getReadValueId().getAttributeId());
  }

  private static boolean isZeroIntervalValue(DataItem item) {
    return item.getSamplingInterval() == 0 && isValueAttribute(item);
  }

  private static boolean isPeriodicValue(DataItem item) {
    return item.getSamplingInterval() > 0 && isValueAttribute(item);
  }

  private static long bucketIntervalMs(DataItem item) {
    return Math.max(1L, Math.round(item.getSamplingInterval()));
  }

  // Periodic sampling would collapse a complete MTConnect time series into its last point.
  // A fresh read honors the session, filters, index range and any changes in model generation.
  void changed(UaNode node) {
    NodeId id = node.getNodeId();
    if (hasZeroInterval) {
      Set<DataItem> zeroItems = changes.get(id);
      if (zeroItems != null) {
        for (DataItem item : zeroItems) {
          sample(item, node);
        }
      }
    }

    if (hasPeriodic) {
      markPeriodicDirty(id);
    }
  }

  void changed(NodeId id) {
    if (hasZeroInterval) {
      Set<DataItem> zeroItems = changes.get(id);
      if (zeroItems != null) {
        UaNode node = getNodeManager().get(id);
        for (DataItem item : zeroItems) {
          sample(item, node);
        }
      }
    }

    if (hasPeriodic) {
      markPeriodicDirty(id);
    }
  }

  private void markPeriodicDirty(NodeId id) {
    Set<DataItem> periodicItems = periodicByNode.get(id);
    if (periodicItems != null) {
      for (DataItem item : periodicItems) {
        if (item.isSamplingEnabled()) {
          PeriodicBucket bucket = periodicBucketByItem.get(item);
          if (bucket != null) {
            bucket.markDirty(item);
          }
        }
      }
    }
  }

  void resampleZeroIntervalItems() {
    for (Map.Entry<NodeId, Set<DataItem>> entry : changes.entrySet()) {
      Set<DataItem> items = entry.getValue();
      if (!items.isEmpty()) {
        UaNode node = getNodeManager().get(entry.getKey());
        for (DataItem item : items) {
          sample(item, node);
        }
      }
    }

    for (Map.Entry<DataItem, PeriodicBucket> entry : periodicBucketByItem.entrySet()) {
      DataItem item = entry.getKey();
      if (item.isSamplingEnabled()) {
        entry.getValue().markDirty(item);
      }
    }
  }

  private void sample(DataItem item) {
    if (!item.isSamplingEnabled()) {
      return;
    }
    ReadValueId readValueId = item.getReadValueId();
    sampleNode(item, readValueId, getNodeManager().get(readValueId.getNodeId()));
  }

  private void sample(DataItem item, UaNode node) {
    if (!item.isSamplingEnabled()) {
      return;
    }
    sampleNode(item, item.getReadValueId(), node);
  }

  private void sampleNode(DataItem item, ReadValueId readValueId, UaNode node) {
    TimestampsToReturn timestamps = item.getTimestampsToReturn();
    if (timestamps == null) {
      timestamps = TimestampsToReturn.Both;
    }

    DataValue value;
    if (node == null) {
      value = DataValue.derivedValue(BAD_NODE_ID_UNKNOWN, timestamps);
    } else {
      var context = new ReadContext(getServer(), item.getSession());
      UInteger attributeId = readValueId.getAttributeId();
      value =
          AttributeId.Value.isEqual(attributeId)
              ? AttributeReader.readAttribute(
                  context,
                  node,
                  AttributeId.Value,
                  timestamps,
                  readValueId.getIndexRange(),
                  readValueId.getDataEncoding())
              : AttributeReader.readAttribute(
                  context,
                  node,
                  attributeId,
                  timestamps,
                  readValueId.getIndexRange(),
                  readValueId.getDataEncoding());
    }
    item.setValue(value);
  }

  private final class PeriodicBucket {
    final long intervalMs;
    final Set<DataItem> items = ConcurrentHashMap.newKeySet();
    final Set<DataItem> dirty = ConcurrentHashMap.newKeySet();
    private volatile ScheduledFuture<?> future;
    private volatile boolean cancelled;

    PeriodicBucket(long intervalMs) {
      this.intervalMs = intervalMs;
    }

    void start() {
      future =
          getServer()
              .getScheduledExecutorService()
              .scheduleWithFixedDelay(this::tick, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    void markDirty(DataItem item) {
      dirty.add(item);
    }

    void tick() {
      if (cancelled || dirty.isEmpty()) {
        return;
      }

      Iterator<DataItem> it = dirty.iterator();
      while (it.hasNext()) {
        DataItem item = it.next();
        // Remove before sampling so a concurrent write re-marks the item for the next tick.
        it.remove();
        if (cancelled) {
          return;
        }
        if (items.contains(item) && item.isSamplingEnabled()) {
          try {
            sample(item);
          } catch (RuntimeException e) {
            logger.warn("Error sampling monitored item {}", item.getReadValueId().getNodeId(), e);
          }
        }
      }
    }

    void cancel() {
      cancelled = true;
      ScheduledFuture<?> scheduled = future;
      if (scheduled != null) {
        scheduled.cancel(false);
      }
      dirty.clear();
      items.clear();
    }
  }

  @Override
  public void onEventItemsCreated(List<EventItem> items) {
    for (EventItem item : items) {
      eventItems.add(item);
      eventItemsByNode.compute(
          item.getReadValueId().getNodeId(),
          (key, registered) -> {
            if (registered == null) {
              registered = ConcurrentHashMap.newKeySet();
            }
            registered.add(item);
            return registered;
          });
    }
  }

  @Override
  public void onEventItemsDeleted(List<EventItem> items) {
    for (EventItem item : items) {
      eventItems.remove(item);
      eventItemsByNode.computeIfPresent(
          item.getReadValueId().getNodeId(),
          (key, registered) -> {
            registered.remove(item);
            return registered.isEmpty() ? null : registered;
          });
    }
  }

  boolean hasEventTargets(
      List<NodeId> ancestors, MtConnectBinding.AgentOptions options, boolean allowServerWide) {
    if (allowServerWide) {
      return true;
    }
    if (eventItemsByNode.isEmpty()) {
      return false;
    }
    for (int i = 0, size = ancestors.size(); i < size; i++) {
      Set<EventItem> items = eventItemsByNode.get(ancestors.get(i));
      if (items != null) {
        for (EventItem item : items) {
          if (item.isSamplingEnabled()
              && options.allowEvents().test(Optional.ofNullable(item.getSession()))) {
            return true;
          }
        }
      }
    }
    return false;
  }

  void publish(
      BaseEventTypeNode event,
      List<NodeId> ancestors,
      MtConnectBinding.AgentOptions options,
      boolean allowServerWide) {
    // Milo routes Server subscriptions through its notifier. For individual components
    // only deliver events originating in the monitored subtree.
    if (allowServerWide) {
      getServer().getEventNotifier().fire(event);
    }
    if (eventItemsByNode.isEmpty()) {
      return;
    }
    for (int i = 0, size = ancestors.size(); i < size; i++) {
      Set<EventItem> items = eventItemsByNode.get(ancestors.get(i));
      if (items != null) {
        for (EventItem item : items) {
          if (item.isSamplingEnabled()
              && options.allowEvents().test(Optional.ofNullable(item.getSession()))) {
            item.onEvent(event);
          }
        }
      }
    }
  }
}
