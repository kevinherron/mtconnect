package com.kevinherron.opcua.mtconnect;

import com.kevinherron.opcua.mtconnect.model.types.MTSeverityDataType;
import com.kevinherron.opcua.mtconnect.model.types.QualifierDataType;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.items.EventItem;
import org.eclipse.milo.opcua.sdk.server.methods.AbstractMethodInvocationHandler.InvocationContext;
import org.eclipse.milo.opcua.sdk.server.methods.MethodInvocationHandler;
import org.eclipse.milo.opcua.sdk.server.model.objects.ConditionType;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.sdk.server.subscriptions.Subscription;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;

/** Session-scoped Part 9 refresh for hosts that delegate their entire condition store to us. */
final class ConditionRefresh implements AutoCloseable {
  private final OpcUaServer server;
  private final EventNodes eventNodes;
  private final Map<NodeId, Notification> retained = new ConcurrentHashMap<>();
  private final Set<Subscription> refreshing = ConcurrentHashMap.newKeySet();
  private final Map<UaMethodNode, MethodInvocationHandler> previous = new HashMap<>();
  private final Map<UaMethodNode, MethodInvocationHandler> installed = new HashMap<>();
  private volatile boolean installedFlag;

  ConditionRefresh(OpcUaServer server, EventNodes eventNodes) {
    this.server = server;
    this.eventNodes = eventNodes;
  }

  boolean isInstalled() {
    return installedFlag;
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
    installedFlag = true;
  }

  private UaMethodNode method(NodeId id) {
    return (UaMethodNode) server.getAddressSpaceManager().getManagedNode(id).orElseThrow();
  }

  @Override
  public synchronized void close() {
    installedFlag = false;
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

  void retain(Notification notification) {
    if (!installedFlag) {
      return;
    }
    retained.put(notification.id(), notification);
    if (!installedFlag) {
      retained.remove(notification.id(), notification);
    }
  }

  void remove(NodeId id) {
    if (installedFlag) {
      retained.remove(id);
    }
  }

  Notification retained(NodeId id) {
    return retained.get(id);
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

  void replay(List<EventItem> items) {
    for (EventItem item : items) {
      if (!item.isSamplingEnabled()) {
        continue;
      }
      var source = item.getReadValueId().getNodeId();
      boolean serverWide = NodeIds.Server.equals(source);
      item.onEvent(eventNodes.refreshStartEvent());
      try {
        for (var notification : retained.values()) {
          if ((serverWide || notification.ancestors().contains(source))
              && notification.allowed(item)) {
            item.onEvent(eventNodes.conditionEvent(notification));
          }
        }
      } finally {
        item.onEvent(eventNodes.refreshEndEvent());
      }
    }
  }

  /**
   * Flat immutable condition snapshot retained for Part 9 refresh replays. Replays keep the
   * original event ID, source and timestamps without pinning probe or stream object graphs.
   */
  record Notification(
      NodeId id,
      NodeId eventTypeId,
      ByteString eventId,
      NodeId sourceNode,
      String sourceName,
      DateTime time,
      DateTime receiveTime,
      LocalizedText message,
      UShort severity,
      String conditionName,
      NodeId conditionClassId,
      LocalizedText conditionClassName,
      NodeId[] conditionSubClassId,
      LocalizedText[] conditionSubClassName,
      boolean retain,
      boolean enabled,
      StatusCode quality,
      UShort lastSeverity,
      String clientUserId,
      String dataItemId,
      String mtTypeName,
      String mtSubTypeName,
      MTSeverityDataType mtSeverity,
      String nativeCode,
      String nativeSeverity,
      QualifierDataType qualifier,
      Set<NodeId> ancestors,
      MtConnectBinding.AgentOptions options) {
    boolean allowed(EventItem item) {
      return options.allowEvents().test(Optional.ofNullable(item.getSession()));
    }
  }
}
