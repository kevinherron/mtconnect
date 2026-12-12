package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.milo.opcua.sdk.server.AddressSpace;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredDataItem;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InstanceSpaceTest {
  private OpcUaServer server;
  private MtConnectNamespace namespace;
  private InstanceSpace space;
  private CompanionModel model;

  @BeforeAll
  void start(@TempDir Path dir) {
    var config =
        OpcUaServerConfig.builder()
            .setCertificateManager(
                new DefaultCertificateManager(new FileBasedCertificateQuarantine(dir.toFile())))
            .build();
    server = new OpcUaServer(config, profile -> null);
    namespace = MtConnectNamespace.create(server);
    namespace.startup();
    space = new InstanceSpace(server);
    space.startup();
    model = new CompanionModel(space, namespace);
    server.getEventFactory().startup();
  }

  @AfterAll
  void close() {
    space.shutdown();
    namespace.shutdown();
    server.shutdown().join();
  }

  @Test
  void idlePeriodicItemsDoNotSampleAfterInitialValue() throws Exception {
    var nodes = new Nodes(space, model);
    var variable =
        nodes.variable(
            "sampling/idle",
            nodes.local("idle"),
            NodeIds.BaseDataVariableType,
            NodeIds.Double,
            false,
            new DataValue(new Variant(10.0)));
    nodes.install(null);

    var periodic = new TestDataItem(server, variable.getNodeId(), 25.0, MonitoringMode.Reporting);
    try {
      space.onDataItemsCreated(List.of(periodic));
      assertTrue(space.hasSubscribedItems());
      assertFalse(space.hasZeroIntervalItems(variable.getNodeId()));

      var initial = periodic.await(1, TimeUnit.SECONDS);
      assertEquals(10.0, initial.value().value());
      assertEquals(1, periodic.setValueCalls.get());

      // Multiple ticks with no writes must not call setValue again.
      Thread.sleep(160);
      assertEquals(1, periodic.setValueCalls.get());
      assertTrue(periodic.samples.isEmpty());
    } finally {
      space.onDataItemsDeleted(List.of(periodic));
      nodes.remove();
    }
  }

  @Test
  void periodicValueChangesCoalesceBurstsAndReturnToIdle() throws Exception {
    var nodes = new Nodes(space, model);
    var variable =
        nodes.variable(
            "sampling/burst",
            nodes.local("burst"),
            NodeIds.BaseDataVariableType,
            NodeIds.Double,
            false,
            new DataValue(new Variant(0.0)));
    nodes.install(null);

    var periodic = new TestDataItem(server, variable.getNodeId(), 50.0, MonitoringMode.Reporting);
    try {
      space.onDataItemsCreated(List.of(periodic));
      assertEquals(0.0, periodic.await(1, TimeUnit.SECONDS).value().value());
      int afterInitial = periodic.setValueCalls.get();

      for (int i = 1; i <= 25; i++) {
        variable.setValue(new DataValue(new Variant((double) i)));
      }

      DataValue latest = null;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (System.nanoTime() < deadline) {
        DataValue next = periodic.samples.poll(200, TimeUnit.MILLISECONDS);
        if (next != null) {
          latest = next;
          if (Double.valueOf(25.0).equals(next.value().value())) {
            break;
          }
        }
      }
      assertNotNull(latest);
      assertEquals(25.0, latest.value().value());
      int burstCalls = periodic.setValueCalls.get() - afterInitial;
      assertTrue(burstCalls >= 1 && burstCalls <= 3, "Expected coalesced burst, got " + burstCalls);

      // Once settled, no further samples fire while idle.
      int settledCalls = periodic.setValueCalls.get();
      Thread.sleep(180);
      assertEquals(settledCalls, periodic.setValueCalls.get());
    } finally {
      space.onDataItemsDeleted(List.of(periodic));
      nodes.remove();
    }
  }

  @Test
  void nodeReplacementAndRemovalNotifyPeriodicItems() throws Exception {
    var first = new Nodes(space, model);
    var v1 =
        first.variable(
            "sampling/lifecycle",
            first.local("lifecycle"),
            NodeIds.BaseDataVariableType,
            NodeIds.String,
            false,
            new DataValue(new Variant("v1")));
    first.install(null);

    var periodic = new TestDataItem(server, v1.getNodeId(), 25.0, MonitoringMode.Reporting);
    Nodes active = first;
    try {
      space.onDataItemsCreated(List.of(periodic));
      assertEquals("v1", periodic.await(1, TimeUnit.SECONDS).value().value());

      var second = new Nodes(space, model);
      second.variable(
          "sampling/lifecycle",
          second.local("lifecycle"),
          NodeIds.BaseDataVariableType,
          NodeIds.String,
          false,
          new DataValue(new Variant("v2")));
      second.install(first);
      active = second;

      var replaced = periodic.await(1, TimeUnit.SECONDS);
      assertEquals("v2", replaced.value().value());

      second.remove();
      active = null;

      var removed = periodic.await(1, TimeUnit.SECONDS);
      assertEquals(StatusCodes.Bad_NodeIdUnknown, removed.statusCode().value());
    } finally {
      space.onDataItemsDeleted(List.of(periodic));
      if (active != null) {
        active.remove();
      }
    }
  }

  @Test
  void monitoringModeEnableDeliversCurrentValueImmediatelyForPeriodicItems() throws Exception {
    var nodes = new Nodes(space, model);
    var variable =
        nodes.variable(
            "sampling/mode",
            nodes.local("mode"),
            NodeIds.BaseDataVariableType,
            NodeIds.Int32,
            false,
            new DataValue(new Variant(1)));
    nodes.install(null);

    // Long interval proves mode enable delivers immediately rather than waiting for the next tick.
    var periodic = new TestDataItem(server, variable.getNodeId(), 5000.0, MonitoringMode.Disabled);
    try {
      space.onDataItemsCreated(List.of(periodic));
      assertEquals(0, periodic.setValueCalls.get());

      variable.setValue(new DataValue(new Variant(42)));
      Thread.sleep(60);
      assertEquals(0, periodic.setValueCalls.get());

      periodic.setMonitoringMode(MonitoringMode.Reporting);
      space.onMonitoringModeChanged(List.of(periodic));

      var delivered = periodic.samples.poll(100, TimeUnit.MILLISECONDS);
      assertNotNull(delivered);
      assertEquals(42, delivered.value().value());
      assertEquals(1, periodic.setValueCalls.get());

      // Disabling again suppresses subsequent writes.
      periodic.setMonitoringMode(MonitoringMode.Disabled);
      space.onMonitoringModeChanged(List.of(periodic));
      variable.setValue(new DataValue(new Variant(99)));
      Thread.sleep(60);
      assertEquals(1, periodic.setValueCalls.get());
    } finally {
      space.onDataItemsDeleted(List.of(periodic));
      nodes.remove();
    }
  }

  @Test
  void resampleZeroIntervalItemsRefreshesZeroImmediatelyAndMarksEnabledPeriodicDirty()
      throws Exception {
    var nodes = new Nodes(space, model);
    var variable =
        nodes.variable(
            "sampling/resample",
            nodes.local("resample"),
            NodeIds.BaseDataVariableType,
            NodeIds.String,
            false,
            new DataValue(new Variant("steady")));
    nodes.install(null);

    var zero = new TestDataItem(server, variable.getNodeId(), 0.0, MonitoringMode.Reporting);
    var periodicEnabled =
        new TestDataItem(server, variable.getNodeId(), 30.0, MonitoringMode.Reporting);
    var periodicDisabled =
        new TestDataItem(server, variable.getNodeId(), 30.0, MonitoringMode.Disabled);
    try {
      space.onDataItemsCreated(List.of(zero, periodicEnabled, periodicDisabled));
      assertEquals("steady", zero.await(1, TimeUnit.SECONDS).value().value());
      assertEquals("steady", periodicEnabled.await(1, TimeUnit.SECONDS).value().value());
      assertEquals(0, periodicDisabled.setValueCalls.get());

      zero.samples.clear();
      periodicEnabled.samples.clear();

      space.resampleZeroIntervalItems();

      // Zero-interval item is sampled synchronously.
      var zeroSample = zero.samples.poll();
      assertNotNull(zeroSample);
      assertEquals("steady", zeroSample.value().value());

      // Enabled periodic item is marked dirty and sampled on its next scheduled tick.
      var periodicSample = periodicEnabled.await(1, TimeUnit.SECONDS);
      assertEquals("steady", periodicSample.value().value());

      // Disabled periodic item stays untouched, and enabled periodic item returns to idle.
      int callsAfterResample = periodicEnabled.setValueCalls.get();
      Thread.sleep(120);
      assertEquals(callsAfterResample, periodicEnabled.setValueCalls.get());
      assertEquals(0, periodicDisabled.setValueCalls.get());
    } finally {
      space.onDataItemsDeleted(List.of(zero, periodicEnabled, periodicDisabled));
      nodes.remove();
    }
  }

  @Test
  void modifyTransitionsBetweenZeroIntervalAndPeriodicIntervalsCleanly() throws Exception {
    var nodes = new Nodes(space, model);
    var variable =
        nodes.variable(
            "sampling/modify",
            nodes.local("modify"),
            NodeIds.BaseDataVariableType,
            NodeIds.Int32,
            false,
            new DataValue(new Variant(1)));
    nodes.install(null);

    var item = new TestDataItem(server, variable.getNodeId(), 0.0, MonitoringMode.Reporting);
    try {
      space.onDataItemsCreated(List.of(item));
      assertTrue(space.hasZeroIntervalItems(variable.getNodeId()));
      assertEquals(1, item.await(1, TimeUnit.SECONDS).value().value());

      // 0ms delivers synchronously.
      variable.setValue(new DataValue(new Variant(2)));
      assertEquals(2, item.samples.poll().value().value());

      // Transition 0ms -> 30ms periodic.
      item.setInterval(30.0);
      space.onDataItemsModified(List.of(item));
      assertFalse(space.hasZeroIntervalItems(variable.getNodeId()));
      assertTrue(space.hasSubscribedItems());
      // Drain the dirty-on-modify sample.
      assertEquals(2, item.await(1, TimeUnit.SECONDS).value().value());

      // Writes are now buffered until the periodic tick.
      variable.setValue(new DataValue(new Variant(3)));
      assertNull(item.samples.poll());
      assertEquals(3, item.await(1, TimeUnit.SECONDS).value().value());

      // Transition 30ms -> 60ms periodic bucket.
      item.setInterval(60.0);
      space.onDataItemsModified(List.of(item));
      assertEquals(3, item.await(1, TimeUnit.SECONDS).value().value());
      variable.setValue(new DataValue(new Variant(4)));
      assertEquals(4, item.await(1, TimeUnit.SECONDS).value().value());

      // Transition 60ms periodic -> 0ms exception-based.
      item.setInterval(0.0);
      space.onDataItemsModified(List.of(item));
      assertTrue(space.hasZeroIntervalItems(variable.getNodeId()));
      assertEquals(4, item.samples.poll().value().value());

      variable.setValue(new DataValue(new Variant(5)));
      assertEquals(5, item.samples.poll().value().value());

      // Delete removes all tracking and cancels buckets.
      space.onDataItemsDeleted(List.of(item));
      assertFalse(space.hasZeroIntervalItems(variable.getNodeId()));
      assertFalse(space.hasSubscribedItems());
    } finally {
      space.onDataItemsDeleted(List.of(item));
      nodes.remove();
    }
  }

  @Test
  void directReadAndNonValueSubscriptionsWorkCorrectly() throws Exception {
    var nodes = new Nodes(space, model);
    var variable =
        nodes.variable(
            "sampling/read",
            nodes.local("read"),
            NodeIds.BaseDataVariableType,
            NodeIds.String,
            false,
            new DataValue(new Variant("hello")));
    nodes.install(null);

    var missingId = new NodeId(space.getNamespaceIndex(), "sampling/does-not-exist");
    var session =
        new Session(
            server,
            new NodeId(1, "test-session"),
            "test-session",
            Duration.ofMinutes(1),
            null,
            null,
            uint(0),
            null,
            1L,
            null);
    var nonValueItem =
        new TestDataItem(
            server,
            session,
            variable.getNodeId(),
            AttributeId.DisplayName,
            50.0,
            MonitoringMode.Reporting);
    try {
      var readContext = new AddressSpace.ReadContext(server, null);
      var results =
          space.read(
              readContext,
              0.0,
              TimestampsToReturn.Both,
              List.of(
                  new ReadValueId(variable.getNodeId(), AttributeId.Value.uid(), null, null),
                  new ReadValueId(variable.getNodeId(), AttributeId.DisplayName.uid(), null, null),
                  new ReadValueId(missingId, AttributeId.Value.uid(), null, null)));

      assertEquals(3, results.size());
      assertEquals(StatusCode.GOOD, results.get(0).statusCode());
      assertEquals("hello", results.get(0).value().value());
      assertEquals(StatusCode.GOOD, results.get(1).statusCode());
      assertEquals(LocalizedText.english("read"), results.get(1).value().value());
      assertEquals(StatusCodes.Bad_NodeIdUnknown, results.get(2).statusCode().value());

      // Non-Value subscriptions still route through SubscriptionModel cleanly.
      space.onDataItemsCreated(List.of(nonValueItem));
      assertFalse(space.hasSubscribedItems());
      var displayName = nonValueItem.await(2, TimeUnit.SECONDS);
      assertEquals(LocalizedText.english("read"), displayName.value().value());
    } finally {
      space.onDataItemsDeleted(List.of(nonValueItem));
      nodes.remove();
    }
  }

  private static final class TestDataItem extends MonitoredDataItem {
    final LinkedBlockingQueue<DataValue> samples = new LinkedBlockingQueue<>();
    final AtomicInteger setValueCalls = new AtomicInteger();
    private volatile double interval;

    TestDataItem(OpcUaServer server, NodeId id, double interval, MonitoringMode mode) {
      this(server, null, id, AttributeId.Value, interval, mode);
    }

    TestDataItem(
        OpcUaServer server,
        Session session,
        NodeId id,
        AttributeId attribute,
        double interval,
        MonitoringMode mode) {
      super(
          server,
          session,
          uint(1),
          uint(1),
          new ReadValueId(id, attribute.uid(), null, null),
          mode,
          TimestampsToReturn.Both,
          uint(1),
          interval,
          uint(1),
          true);
      this.interval = interval;
    }

    void setInterval(double interval) {
      this.interval = interval;
    }

    @Override
    public double getSamplingInterval() {
      return interval;
    }

    @Override
    public void setValue(DataValue value) {
      setValueCalls.incrementAndGet();
      samples.add(value);
    }

    DataValue await(long timeout, TimeUnit unit) throws InterruptedException {
      DataValue value = samples.poll(timeout, unit);
      assertNotNull(value, "Timed out waiting for sample");
      return value;
    }
  }
}
