package com.kevinherron.ignition.mtconnect;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.LinkedBlockingQueue;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.structured.ContentFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EventFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.SimpleAttributeOperand;

/** Preserve wire order, including unexpected MTConnect events. Ignore unrelated Gateway events. */
final class EventStream implements AutoCloseable {
  private final LinkedBlockingQueue<Variant[]> reports = new LinkedBlockingQueue<>();
  private final OpcUaSubscription subscription;
  private final Ua ua;
  private final NodeId notifier;

  record Event(
      NodeId type,
      ByteString id,
      NodeId source,
      DateTime time,
      String message,
      int severity,
      NodeId condition,
      Boolean retained,
      String state,
      String code,
      String item,
      StatusCode quality) {}

  EventStream(Ua ua, NodeId notifier) throws UaException {
    this.ua = ua;
    this.notifier = notifier;
    var filter =
        new EventFilter(
            new SimpleAttributeOperand[] {
              field("EventType"),
              field("EventId"),
              field("SourceNode"),
              field("Time"),
              field("Message"),
              field("Severity"),
              new SimpleAttributeOperand(
                  NodeIds.ConditionType, new QualifiedName[0], AttributeId.NodeId.uid(), null),
              field("Retain"),
              companion("ActiveState"),
              companion("NativeCode"),
              companion("DataItemId"),
              field("Quality")
            },
            new ContentFilter(null));
    var item = OpcUaMonitoredItem.newEventItem(notifier, filter);
    item.setQueueSize(uint(64));
    item.setEventValueListener((ignored, values) -> reports.add(values));
    subscription = ua.subscribe(item);
  }

  Event next() throws InterruptedException {
    long deadline = System.nanoTime() + SECONDS.toNanos(15);
    while (System.nanoTime() < deadline) {
      var fields = reports.poll(deadline - System.nanoTime(), NANOSECONDS);
      if (fields == null) break;
      var type = assertInstanceOf(NodeId.class, fields[0].value());
      if (type.getNamespaceIndex().intValue() != ua.companion) continue;
      var id = assertInstanceOf(ByteString.class, fields[1].value());
      assertFalse(id.isNullOrEmpty());
      return new Event(
          type,
          id,
          (NodeId) fields[2].value(),
          (DateTime) fields[3].value(),
          ((LocalizedText) fields[4].value()).getText(),
          ((Number) fields[5].value()).intValue(),
          (NodeId) fields[6].value(),
          (Boolean) fields[7].value(),
          fields[8].value() instanceof LocalizedText state ? state.getText() : null,
          (String) fields[9].value(),
          (String) fields[10].value(),
          (StatusCode) fields[11].value());
    }
    throw new AssertionError("No MTConnect event on " + notifier);
  }

  private static SimpleAttributeOperand field(String name) {
    return new SimpleAttributeOperand(
        NodeIds.BaseEventType,
        new QualifiedName[] {new QualifiedName(0, name)},
        AttributeId.Value.uid(),
        null);
  }

  private SimpleAttributeOperand companion(String name) {
    return new SimpleAttributeOperand(
        ua.model(4326),
        new QualifiedName[] {new QualifiedName(ua.companion, name)},
        AttributeId.Value.uid(),
        null);
  }

  @Override
  public void close() throws UaException {
    subscription.delete();
  }
}
