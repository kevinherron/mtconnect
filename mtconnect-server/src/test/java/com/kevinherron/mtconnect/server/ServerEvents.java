package com.kevinherron.mtconnect.server;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.kevinherron.mtconnect.server.ControlledAgent.Snapshot;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.CallMethodRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;

/** Server-wide event monitoring and retained condition refresh over a live UA session. */
final class ServerEvents {
  private final OpcUaClient client;
  private final int companion;
  private final LinkedBlockingQueue<Variant[]> events = new LinkedBlockingQueue<>();

  record Activation(ByteString eventId, NodeId source, DateTime time, DateTime receiveTime) {
    static Activation from(Variant[] fields) {
      return new Activation(
          assertInstanceOf(ByteString.class, fields[10].value()),
          assertInstanceOf(NodeId.class, fields[6].value()),
          assertInstanceOf(DateTime.class, fields[3].value()),
          assertInstanceOf(DateTime.class, fields[11].value()));
    }
  }

  ServerEvents(OpcUaClient client, int companion) {
    this.client = client;
    this.companion = companion;
  }

  OpcUaMonitoredItem monitoredItem() {
    return monitoredItem(NodeIds.Server, events);
  }

  Map<NodeId, Activation> conditions(Snapshot expected, NodeId alarm, boolean retained)
      throws Exception {
    Map<NodeId, Activation> ids = new HashMap<>();
    Set<String> codes = new HashSet<>();
    boolean message = false;
    while (ids.size() < 2 || !message) {
      var event = events.poll(5, SECONDS);
      assertNotNull(event, "Missing MTConnect events after conditions " + ids);
      Object type = event[0].value();
      if (new NodeId(companion, 4326).equals(type)) {
        assertEquals("SystemCondition", event[1].value());
        assertEquals(new DateTime(expected.time()), event[3].value());
        assertEquals(alarm, event[6].value());
        assertEquals(retained, event[7].value());
        assertEquals(
            retained ? "Active" : "Inactive",
            assertInstanceOf(LocalizedText.class, event[8].value()).getText());
        var condition = assertInstanceOf(NodeId.class, event[9].value());
        var activation = Activation.from(event);
        assertNull(ids.put(condition, activation), "Repeated condition id " + condition);
        int severity = assertInstanceOf(Number.class, event[2].value()).intValue();
        if (retained) {
          String code = assertInstanceOf(String.class, event[5].value());
          codes.add(code);
          assertEquals("X99".equals(code) ? 1000 : 500, severity);
          assertEquals(
              "X99".equals(code) ? "Overtravel" : "Low pressure",
              assertInstanceOf(LocalizedText.class, event[4].value()).getText());
        } else {
          assertEquals(0, severity);
        }
      } else if (new NodeId(companion, 2656).equals(type)) {
        assertEquals(
            "Part " + expected.revision(),
            assertInstanceOf(LocalizedText.class, event[4].value()).getText());
        message = true;
      }
    }
    if (retained) assertEquals(Set.of("X99", "Y55"), codes);
    return ids;
  }

  /** A late subscriber must reconstruct all active conditions without replaying old messages. */
  void checkRefresh(NodeId device, Map<NodeId, Activation> retained) throws Exception {
    var late = new OpcUaSubscription(client, 50.0);
    late.create();
    var subscriptionId = new Variant(late.getSubscriptionId().orElseThrow());
    try {
      var replay = new LinkedBlockingQueue<Variant[]>();
      var subtree = new LinkedBlockingQueue<Variant[]>();
      var monitored = monitoredItem(NodeIds.Server, replay);
      var component = monitoredItem(device, subtree);
      late.addMonitoredItems(List.of(monitored, component));
      late.synchronizeMonitoredItems();
      assertTrue(monitored.getCreateResult().orElseThrow().isGood());
      assertTrue(component.getCreateResult().orElseThrow().isGood());

      var itemId = new Variant(monitored.getMonitoredItemId().orElseThrow());
      assertEquals(
          StatusCode.GOOD, refresh(NodeIds.ConditionType_ConditionRefresh, subscriptionId));
      checkReplay(replay, retained);
      checkReplay(subtree, retained);
      assertEquals(
          StatusCode.GOOD,
          refresh(NodeIds.ConditionType_ConditionRefresh2, subscriptionId, itemId));
      checkReplay(replay, retained);
      assertTrue(subtree.isEmpty(), "ConditionRefresh2 must target just the requested item");
      assertTrue(events.isEmpty(), "Refresh must not reach an unrelated subscription");
      assertEquals(
          new StatusCode(StatusCodes.Bad_MonitoredItemIdInvalid),
          refresh(NodeIds.ConditionType_ConditionRefresh2, subscriptionId, new Variant(uint(0))));
    } finally {
      late.delete();
    }
    assertEquals(
        new StatusCode(StatusCodes.Bad_SubscriptionIdInvalid),
        refresh(NodeIds.ConditionType_ConditionRefresh, subscriptionId));
  }

  private StatusCode refresh(NodeId method, Variant... arguments) throws Exception {
    var request = new CallMethodRequest(NodeIds.ConditionType, method, arguments);
    var results = client.call(List.of(request)).getResults();
    assertNotNull(results);
    assertEquals(1, results.length);
    return results[0].getStatusCode();
  }

  private void checkReplay(LinkedBlockingQueue<Variant[]> replay, Map<NodeId, Activation> retained)
      throws InterruptedException {
    var start = replay.poll(5, SECONDS);
    assertNotNull(start, "Missing RefreshStart");
    assertEquals(NodeIds.RefreshStartEventType, start[0].value());

    Map<NodeId, Activation> refreshed = new HashMap<>();
    for (int i = 0; i < retained.size(); i++) {
      var event = replay.poll(5, SECONDS);
      assertNotNull(event, "Missing retained condition");
      assertEquals(new NodeId(companion, 4326), event[0].value());
      assertEquals(true, event[7].value());
      refreshed.put((NodeId) event[9].value(), Activation.from(event));
    }
    assertEquals(retained, refreshed, "Refresh must preserve identity, source and timestamps");

    var end = replay.poll(5, SECONDS);
    assertNotNull(end, "Missing RefreshEnd");
    assertEquals(NodeIds.RefreshEndEventType, end[0].value());
  }

  private OpcUaMonitoredItem monitoredItem(NodeId source, LinkedBlockingQueue<Variant[]> queue) {
    var filter =
        new EventFilter(
            new SimpleAttributeOperand[] {
              field("EventType"),
              field("SourceName"),
              field("Severity"),
              field("Time"),
              field("Message"),
              new SimpleAttributeOperand(
                  new NodeId(companion, 4326),
                  new QualifiedName[] {new QualifiedName(companion, "NativeCode")},
                  AttributeId.Value.uid(),
                  null),
              field("SourceNode"),
              field("Retain"),
              new SimpleAttributeOperand(
                  new NodeId(companion, 4326),
                  new QualifiedName[] {new QualifiedName(companion, "ActiveState")},
                  AttributeId.Value.uid(),
                  null),
              new SimpleAttributeOperand(
                  NodeIds.ConditionType, new QualifiedName[0], AttributeId.NodeId.uid(), null),
              field("EventId"),
              field("ReceiveTime")
            },
            new ContentFilter(null));
    var eventItem = OpcUaMonitoredItem.newEventItem(source, filter);
    eventItem.setQueueSize(uint(10));
    eventItem.setEventValueListener((item, values) -> queue.add(values));
    return eventItem;
  }

  private static SimpleAttributeOperand field(String name) {
    return new SimpleAttributeOperand(
        NodeIds.BaseEventType,
        new QualifiedName[] {new QualifiedName(0, name)},
        AttributeId.Value.uid(),
        null);
  }
}
