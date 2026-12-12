package com.kevinherron.ignition.mtconnect;

import static java.util.concurrent.TimeUnit.MINUTES;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Retain the original data and event items while new sessions join and leave under load. */
@Tag("soak")
class SoakIT extends GatewayTest {
  private static final List<String> FAILURES =
      List.of("offline", "gap", "restart", "overrun", "truncated", "malformed");
  private final Map<String, Mill.Machine> machines = new LinkedHashMap<>();

  @Test
  @Timeout(value = 105, unit = MINUTES)
  void sustainedLossRecoveryAndConcurrentProduction() throws Exception {
    int minutes = Integer.parseInt(System.getProperty("gateway.soak.minutes", "15"));
    assertTrue(minutes >= 1 && minutes <= 90, "gateway.soak.minutes must be 1..90");
    var target = start("Target");
    var peer = start("Peer");
    var tools = start("Tools");
    var model = start("Model");
    var position = ua.id("agent/Target/device/mill-01/item/xpos");
    var healthy = ua.id("agent/Peer/device/mill-01/item/xpos");
    var counter = ua.id("agent/Tools/asset/EM-12/LifeCycle/ToolLife/MINUTES");
    var original = ua.id("agent/Model/device/mill-01/item/ypos");
    var moved = ua.id("agent/Model/device/aux-01/item/ypos");
    eventually(() -> assertEquals(86.0, ua.read(counter)));
    int cycles = 0;
    long begin = System.nanoTime();
    long reportAt = begin + MINUTES.toNanos(1);
    try (var fast = ua.watch(position, 0);
        var slow = ua.watch(position, 250);
        var stable = ua.watch(healthy, 0);
        var events = new EventStream(ua, ua.id("agent/Peer/device/mill-01"));
        var life = ua.watch(counter, 0);
        var axis = ua.watch(original, 0)) {
      fast.good(125.25);
      slow.good(125.25);
      stable.good(125.25);
      life.good(86.0);
      axis.good(-48.5);
      while (System.nanoTime() - begin < MINUTES.toNanos(minutes) || cycles < FAILURES.size()) {
        String failure = FAILURES.get(cycles % FAILURES.size());
        int n = ++cycles;
        try {
          if (failure.equals("offline") || failure.equals("restart")) target.step(failure);
          else target.inject(failure, Integer.toString(n));
          assertEquals(StatusCodes.Bad_NoCommunication, fast.next().statusCode().value());
          if (failure.equals("offline")) slow.bad(StatusCodes.Bad_NoCommunication);

          // A new client must agree with the retained subscription during the outage.
          try (var incoming = Ua.connect(gateway);
              var temporary = incoming.watch(healthy, 0)) {
            var initial = temporary.next();
            assertTrue(initial.statusCode().isGood(), initial::toString);
            assertEquals(n == 1 ? 125.25 : n - 1.0, initial.value().value());
            peer.position(Integer.toString(n));
            var time = new DateTime(peer.sourceTime());
            peer.condition("Warning", "P1", "Cycle " + n);
            int remaining = 80 - n % 80;
            tools.tool(remaining, n);
            for (var monitor : List.of(stable, temporary)) {
              var value = monitor.next();
              assertTrue(value.statusCode().isGood(), value::toString);
              assertEquals((double) n, value.value().value());
              assertEquals(time, value.sourceTime());
            }
            var alarm = events.next();
            assertEquals("Cycle " + n, alarm.message());
            assertEquals(true, alarm.retained());
            peer.condition("Normal", "P1", "OK");
            var cleared = events.next();
            assertEquals(alarm.condition(), cleared.condition());
            assertEquals(false, cleared.retained());
            assertNotEquals(alarm.id(), cleared.id());
            assertEquals(
                new DateTime(tools.sourceTime()), life.good((double) remaining).sourceTime());
          }

          if (failure.equals("offline")) {
            assertEquals(StatusCodes.Bad_NoCommunication, ua.value(position).statusCode().value());
            target.position(Integer.toString(n));
            target.step("online");
          }
          double restored = failure.equals("restart") ? 125.25 : n;
          fast.good(restored);
          slow.good(restored);
          // A real /sample after /current proves resumption and resets the retry backoff.
          target.position(Double.toString(n + 0.5));
          assertEquals(new DateTime(target.sourceTime()), fast.good(n + 0.5).sourceTime());
          slow.good(n + 0.5);
          synchronizedWith("Target", target);
          synchronizedWith("Peer", peer);

          if (n % FAILURES.size() == 0) {
            model.step("switch");
            axis.bad(StatusCodes.Bad_NodeIdUnknown);
            eventually(() -> assertEquals(-48.5, ua.read(moved)));
            model.step("switch");
            axis.good(-48.5);
            assertEquals(StatusCodes.Bad_NodeIdUnknown, ua.value(moved).statusCode().value());
            synchronizedWith("Model", model);
          }
          if (System.nanoTime() >= reportAt && reportAt < begin + MINUTES.toNanos(minutes)) {
            checkpoint(begin, n);
            reportAt = System.nanoTime() + MINUTES.toNanos(1);
          }
        } catch (Exception | AssertionError e) {
          throw new AssertionError("Recovery cycle " + n + " (" + failure + ") failed", e);
        }
      }
    }
    checkpoint(begin, cycles);
    for (String name : machines.keySet()) gateway.delete(name);
    gateway.awaitWorkers();
  }

  private Mill.Machine start(String name) throws Exception {
    var source = mill.machine(name);
    machines.put(name, source);
    gateway.create(name, source.url());
    gateway.awaitStatus(name, "Connected");
    return source;
  }

  private void synchronizedWith(String name, Mill.Machine machine) throws Exception {
    var cursor = ua.id("agent/" + name + "/property/NextSequence");
    eventually(() -> assertEquals(ulong(machine.sequence()), ua.read(cursor)));
  }

  private void checkpoint(long begin, int cycles) throws Exception {
    gateway.awaitWorkers(machines.keySet().toArray(String[]::new));
    var folder = ua.child(NodeIds.ObjectsFolder, "MTConnectDevices");
    for (String name : machines.keySet()) {
      assertEquals(ua.id("agent/" + name), ua.child(folder, name));
      gateway.awaitStatus(name, "Connected");
      assertSynchronized(name, machines.get(name));
    }
    System.out.printf(
        "Soak completed %d recovery cycles in %.1fs%n", cycles, (System.nanoTime() - begin) / 1e9);
  }
}
