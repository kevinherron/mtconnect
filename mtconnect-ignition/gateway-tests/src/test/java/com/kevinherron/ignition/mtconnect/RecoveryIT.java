package com.kevinherron.ignition.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.Test;

class RecoveryIT extends GatewayTest {
  @Test
  void waitsForAConsistentProbeAndCurrentBeforePublishingTheMachine() throws Exception {
    var source = mill.machine("snapshot");
    source.step("malformed-probe");
    gateway.create("Snapshot", source.url());
    gateway.awaitStatus("Snapshot", "Disconnected");
    var connected = ua.id("agent/Snapshot/property/Connected");
    var cursor = ua.id("agent/Snapshot/property/NextSequence");
    assertEquals(0, source.requests("current"));
    assertEquals(
        StatusCodes.Bad_NodeIdUnknown, ua.value(position("Snapshot")).statusCode().value());

    try (var health = ua.watch(connected, 0)) {
      health.good(false);
      source.step("mismatched-current");
      // The second attempt proves the follower rejected the first snapshot and retried.
      eventually(() -> assertTrue(source.requests("current") >= 2, "Missing current retries"));
      gateway.awaitStatus("Snapshot", "Disconnected");
      assertEquals(0, source.requests("sample"));
      assertEquals(false, ua.read(connected));
      assertEquals(StatusCodes.Bad_NoCommunication, ua.value(cursor).statusCode().value());
      assertEquals(
          StatusCodes.Bad_NodeIdUnknown, ua.value(position("Snapshot")).statusCode().value());

      source.position("74.5");
      source.step("consistent");
      health.good(true);
      gateway.awaitStatus("Snapshot", "Connected");
      var initial = ua.value(position("Snapshot"));
      assertTrue(initial.statusCode().isGood(), initial::toString);
      assertEquals(74.5, initial.value().value());
      assertEquals(new DateTime(source.sourceTime()), initial.sourceTime());
      assertSynchronized("Snapshot", source);
    }
  }

  @Test
  void resynchronizesTheSameMonitoredItemAfterEachDamagedSample() throws Exception {
    var source = mill.machine("transport");
    gateway.create("Transport", source.url(), 100, 750, 16_384);
    var position = position("Transport");
    eventually(() -> assertEquals(125.25, ua.read(position)));

    try (var watch = ua.watch(position, 0)) {
      watch.good(125.25);
      double expected = 40.0;
      for (String fault :
          List.of("gap", "overrun", "malformed", "oversized", "truncated", "headers", "body")) {
        long probes = source.requests("probe");
        long snapshots = source.requests("current");
        source.inject(fault, Double.toString(++expected));
        // A damaged page must not publish partial readings before the outage.
        var loss = watch.next();
        assertEquals(
            StatusCodes.Bad_NoCommunication,
            loss.statusCode().value(),
            () -> fault + " reported " + loss);
        assertNull(loss.value().value(), fault);
        var recovery = watch.good(expected);
        assertEquals(new DateTime(source.sourceTime()), recovery.sourceTime(), fault);
        assertEquals(1, source.requests(fault), fault);
        assertTrue(source.requests("probe") > probes, "Missing probe after " + fault);
        assertTrue(source.requests("current") > snapshots, "Missing current after " + fault);
        assertSynchronized("Transport", source);

        // Confirm polling resumed before arming the next fault.
        long samples = source.requests("sample");
        eventually(
            () -> assertTrue(source.requests("sample") > samples, "No sample after " + fault));
      }
    }
  }

  @Test
  void acceptsTheSameCompressedSampleWhenTheDocumentLimitAllowsIt() throws Exception {
    var source = mill.machine("large");
    gateway.create("Large", source.url(), 100, 2000, 131_072);
    var position = position("Large");
    eventually(() -> assertEquals(125.25, ua.read(position)));
    try (var watch = ua.watch(position, 0)) {
      watch.good(125.25);
      long probes = source.requests("probe");
      source.inject("oversized", "80.75");
      for (double expected : List.of(99.5, 80.75)) {
        var point = watch.next();
        assertTrue(point.statusCode().isGood(), point.toString());
        assertEquals(expected, point.value().value());
      }
      assertEquals(1, source.requests("oversized"));
      assertEquals(probes, source.requests("probe"));
      assertSynchronized("Large", source);
    }
  }

  @Test
  void unavailableAtStartupThenRetriesWithoutStallingAnotherDevice() throws Exception {
    var source = mill.machine("west");
    var peer = mill.machine("east");
    source.step("offline");
    peer.position("78.25");
    gateway.create("West", source.url());
    gateway.create("East", peer.url());
    gateway.awaitStatus("West", "Disconnected");
    gateway.awaitStatus("East", "Connected");
    var connected = ua.id("agent/West/property/Connected");
    var instance = ua.id("agent/West/property/InstanceId");
    var cursor = ua.id("agent/West/property/NextSequence");
    var contact = ua.id("agent/West/property/LastContact");
    assertEquals(false, ua.read(connected));
    assertEquals(StatusCodes.Bad_NoCommunication, ua.value(cursor).statusCode().value());
    assertEquals(78.25, ua.read(position("East")));

    source.step("online");
    gateway.awaitStatus("West", "Connected");
    assertSynchronized("West", source);
    try (var west = ua.watch(position("West"), 0);
        var availability = ua.watch(ua.id("agent/West/device/mill-01/item/availability"), 0);
        var east = ua.watch(position("East"), 150)) {
      west.good(125.25);
      east.good(78.25);
      availability.good(uint(0));
      source.available(false);
      var unavailableAt = new DateTime(source.sourceTime());
      assertEquals(unavailableAt, availability.bad(StatusCodes.Bad_NotConnected).sourceTime());
      assertEquals(true, ua.read(connected));
      assertEquals(125.25, ua.read(position("West")));

      source.step("offline");
      west.bad(StatusCodes.Bad_NoCommunication);
      availability.bad(StatusCodes.Bad_NoCommunication);
      var lastContact = ua.read(contact);
      gateway.awaitStatus("West", "Disconnected");
      long probes = source.requests("probe");
      eventually(
          () -> assertTrue(source.requests("probe") >= probes + 2, "No retries during outage"));
      assertEquals(false, ua.read(connected));
      assertEquals(lastContact, ua.read(contact));
      assertEquals(ulong(source.instance()), ua.read(instance));
      assertEquals(StatusCodes.Bad_NoCommunication, ua.value(cursor).statusCode().value());

      peer.position("80");
      assertEquals(new DateTime(peer.sourceTime()), east.good(80.0).sourceTime());
      assertSynchronized("East", peer);
      source.position("45");
      source.step("online");
      assertEquals(new DateTime(source.sourceTime()), west.good(45.0).sourceTime());
      // Communication recovered, but the last native availability is still UNAVAILABLE.
      assertEquals(unavailableAt, availability.bad(StatusCodes.Bad_NotConnected).sourceTime());
      gateway.awaitStatus("West", "Connected");
      assertSynchronized("West", source);
      source.available(true);
      assertEquals(new DateTime(source.sourceTime()), availability.good(uint(0)).sourceTime());

      // Fresh instance, cursor reset, same device UUID and monitored item.
      long previousInstance = source.instance();
      source.step("restart");
      west.bad(StatusCodes.Bad_NoCommunication);
      west.good(125.25);
      assertTrue(source.instance() > previousInstance);
      assertSynchronized("West", source);
      assertEquals(80.0, ua.read(position("East")));
    }
  }

  @Test
  void movesAnAxisBetweenDevicesAndRestoresItsSubscription() throws Exception {
    var source = mill.machine("moving");
    gateway.create("Moving", source.url());
    var millY = ua.id("agent/Moving/device/mill-01/item/ypos");
    var loaderY = ua.id("agent/Moving/device/aux-01/item/ypos");
    var agent = ua.id("agent/Moving");
    eventually(() -> assertEquals(-48.5, ua.read(millY)));
    try (var watch = ua.watch(millY, 0)) {
      watch.good(-48.5);
      for (int cycle = 0; cycle < 2; cycle++) {
        double previousY = -48.5 + cycle;
        source.step("switch");
        watch.bad(StatusCodes.Bad_NodeIdUnknown);
        eventually(() -> assertEquals(previousY, ua.read(loaderY)));
        assertEquals(
            loaderY, ua.child(agent, "Loader", "Components", "Linear[Y]", "ActualPosition"));
        eventually(() -> assertEquals(uint(0), ua.read(ua.child(agent, "Loader", "Availability"))));
        assertEquals(StatusCodes.Bad_NodeIdUnknown, ua.value(millY).statusCode().value());
        assertEquals(2, source.xml("probe").getElementsByTagNameNS("*", "Device").getLength());
        // Both device streams are live. The former Y address must stay absent
        // while the Loader owns the axis, then report the latest native point.
        double x = 120.0 + cycle;
        source.position(Double.toString(x));
        source.position("y", Double.toString(previousY + 1));
        var yTime = new DateTime(source.sourceTime());
        eventually(() -> assertEquals(x, ua.read(position("Moving"))));
        eventually(() -> assertEquals(previousY + 1, ua.read(loaderY)));
        assertEquals(StatusCodes.Bad_NodeIdUnknown, ua.value(millY).statusCode().value());

        source.step("switch");
        assertEquals(yTime, watch.good(previousY + 1).sourceTime());
        assertEquals(
            millY,
            ua.child(
                agent, "Mill", "Components", "Axes", "Components", "Linear[Y]", "ActualPosition"));
        assertEquals(StatusCodes.Bad_NodeIdUnknown, ua.value(loaderY).statusCode().value());
        assertSynchronized("Moving", source);
      }
    }
  }

  private NodeId position(String agent) {
    return ua.id("agent/" + agent + "/device/mill-01/item/xpos");
  }
}
