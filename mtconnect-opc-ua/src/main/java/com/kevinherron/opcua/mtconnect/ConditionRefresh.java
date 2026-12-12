package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.items.EventItem;
import org.eclipse.milo.opcua.sdk.server.methods.AbstractMethodInvocationHandler.InvocationContext;
import org.eclipse.milo.opcua.sdk.server.methods.MethodInvocationHandler;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.model.objects.ConditionType;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.util.NonceUtil;

/** Session-scoped Part 9 refresh for hosts that delegate their entire condition store to us. */
final class ConditionRefresh implements AutoCloseable {
  private final OpcUaServer server;
  private final Map<NodeId, Notification> retained = new HashMap<>();
  private final Set<Subscription> refreshing = ConcurrentHashMap.newKeySet();
  private final Map<UaMethodNode, MethodInvocationHandler> previous = new HashMap<>();
  private final Map<UaMethodNode, MethodInvocationHandler> installed = new HashMap<>();

  ConditionRefresh(OpcUaServer server) {
    this.server = server;
  }

  synchronized void install() {
    if (!installed.isEmpty()) {
      throw new IllegalStateException("Refresh handlers already installed");
    }
    var all = method(NodeIds.ConditionType_ConditionRefresh);
    var one = method(NodeIds.ConditionType_ConditionRefresh2);

    installed.put(
        all,
        new ConditionType.ConditionRefreshMethod(all) {
          @Override
          protected void invoke(InvocationContext context, UInteger subscription)
              throws UaException {
            refresh(context, subscription, null);
          }
        });
    installed.put(
        one,
        new ConditionType.ConditionRefresh2Method(one) {
          @Override
          protected void invoke(InvocationContext context, UInteger subscription, UInteger item)
              throws UaException {
            refresh(context, subscription, item);
          }
        });
    installed.forEach(
        (method, handler) -> {
          previous.put(method, method.getInvocationHandler());
          method.setInvocationHandler(handler);
        });
  }

  private UaMethodNode method(NodeId id) {
    return (UaMethodNode) server.getAddressSpaceManager().getManagedNode(id).orElseThrow();
  }

  @Override
  public synchronized void close() {
    installed.forEach(
        (method, handler) -> {
          if (method.getInvocationHandler() == handler) {
            method.setInvocationHandler(previous.get(method));
          }
        });
    retained.clear();
    installed.clear();
    previous.clear();
  }

  private void refresh(InvocationContext context, UInteger id, UInteger target) throws UaException {
    var session =
        context.getSession().orElseThrow(() -> new UaException(StatusCodes.Bad_UserAccessDenied));
    var subscription = session.getSubscriptionManager().getSubscription(id);
    if (subscription == null) {
      throw new UaException(StatusCodes.Bad_SubscriptionIdInvalid);
    }
    if (!refreshing.add(subscription)) {
      throw new UaException(StatusCodes.Bad_RefreshInProgress);
    }
    try {
      List<EventItem> items;
      synchronized (subscription) {
        items =
            subscription.getMonitoredItems().values().stream()
                .filter(EventItem.class::isInstance)
                .map(EventItem.class::cast)
                .filter(item -> target == null || target.equals(item.getId()))
                .toList();
      }
      if (target != null && items.isEmpty()) {
        throw new UaException(StatusCodes.Bad_MonitoredItemIdInvalid);
      }
      replay(items);
    } finally {
      refreshing.remove(subscription);
    }
  }

  private synchronized void replay(List<EventItem> items) throws UaException {
    for (EventItem item : items) {
      if (!item.isSamplingEnabled()) {
        continue;
      }
      var source = item.getReadValueId().getNodeId();
      marker(item, NodeIds.RefreshStartEventType, "RefreshStart");
      try {
        for (var event : retained.values()) {
          if ((NodeIds.Server.equals(source) || event.ancestors.contains(source))
              && event.allowed(item)) {
            send(event, item::onEvent);
          }
        }
      } finally {
        marker(item, NodeIds.RefreshEndEventType, "RefreshEnd");
      }
    }
  }

  private void marker(EventItem item, NodeId type, String name) throws UaException {
    var now = DateTime.now();
    var marker =
        new Notification(
            new NodeId(1, UUID.randomUUID()),
            type,
            List.of(),
            MtConnectBinding.AgentOptions.DEFAULT,
            event -> {
              event.setEventId(NonceUtil.generateNonce(16));
              event.setSourceNode(NodeIds.Server);
              event.setSourceName("Server");
              event.setTime(now);
              event.setReceiveTime(now);
              event.setMessage(LocalizedText.english(name));
              event.setSeverity(ushort(0));
            });
    send(marker, item::onEvent);
  }

  // Cache the field initializer rather than a live node graph. Replays keep the
  // original event ID and timestamps. Never publish a replay to other subscriptions.
  record Notification(
      NodeId id,
      NodeId type,
      List<NodeId> ancestors,
      MtConnectBinding.AgentOptions options,
      Consumer<BaseEventTypeNode> initialize) {
    boolean allowed(EventItem item) {
      return options.allowEvents().test(Optional.ofNullable(item.getSession()));
    }
  }

  synchronized void publish(
      Notification notification, boolean retain, Consumer<BaseEventTypeNode> target)
      throws UaException {
    if (retain && !installed.isEmpty()) {
      retained.put(notification.id, notification);
    } else {
      retained.remove(notification.id);
    }
    send(notification, target);
  }

  private void send(Notification notification, Consumer<BaseEventTypeNode> target)
      throws UaException {
    var event = server.getEventFactory().createEvent(notification.id, notification.type);
    try {
      notification.initialize.accept(event);
      target.accept(event);
    } finally {
      event.delete();
    }
  }
}
