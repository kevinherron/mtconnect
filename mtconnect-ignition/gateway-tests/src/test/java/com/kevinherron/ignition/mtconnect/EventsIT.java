package com.kevinherron.ignition.mtconnect;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.junit.jupiter.api.Test;

class EventsIT extends GatewayTest {
  private static final String DEVICE = "agent/Events/device/mill-01";
  private static final String ALARM = DEVICE + "/item/system";
  private final Set<ByteString> eventIds = new HashSet<>();

  @Test
  void liveConditionsAndMessagesAreRoutedToExactlyTheirAncestors() throws Exception {
    var machine = machine();
    try (var server = new EventStream(ua, NodeIds.Server);
        var device = new EventStream(ua, ua.id(DEVICE));
        var axes = new EventStream(ua, ua.id(DEVICE + "/component/axes"));
        var x = new EventStream(ua, ua.id(DEVICE + "/component/x"))) {
      var routes = List.of(server, device, axes, x);
      machine.step("warning");
      var warning = condition(routes, machine, "Motor temperature rising", 500);
      assertEquals("T01", warning.code());
      assertEquals(ua.id(ALARM + "/condition/T01"), warning.condition());
      summary("Warning", "T01");

      machine.step("fault");
      var fault = condition(routes, machine, "Cooling fan stopped", 1000);
      assertEquals("F02", fault.code());
      assertEquals(ua.id(ALARM + "/condition/F02"), fault.condition());
      var message = server.next();
      assertEquals(message, device.next());
      assertTrue(eventIds.add(message.id()));
      assertEquals(ua.model(2656), message.type());
      assertEquals(ua.id(DEVICE + "/item/message"), message.source());
      assertEquals("Inspect X axis fan", message.message());
      assertEquals(new DateTime(machine.sourceTime()), message.time());
      summary("Fault", "T01", "F02");

      // Clear events also prove the device-level message never reached either component.
      machine.step("clear");
      var cleared = new HashSet<NodeId>();
      for (int i = 0; i < 2; i++) {
        var clear = condition(routes, machine, "Cooling restored", 0);
        assertNull(clear.code());
        assertTrue(cleared.add(clear.condition()));
      }
      assertEquals(Set.of(warning.condition(), fault.condition()), cleared);
      summary("Normal");
    }
  }

  @Test
  void escalationCodedClearsAndDisablesPreserveActivationIdentity() throws Exception {
    var machine = machine();
    try (var device = new EventStream(ua, ua.id(DEVICE))) {
      var route = List.of(device);
      machine.condition("Warning", "X1", "Rising");
      var first = condition(route, machine, "Rising", 500);
      machine.condition("Fault", "X1", "Hot");
      var changed = condition(route, machine, "Hot", 1000);
      assertEquals(first.condition(), changed.condition());
      machine.condition("Warning", "X2", "Low coolant");
      var second = condition(route, machine, "Low coolant", 500);
      assertNotEquals(first.condition(), second.condition());
      summary("Fault", "X1", "X2");
      machine.condition("Normal", "X1", "Cool");
      var clear = condition(route, machine, "Cool", 0);
      assertEquals("X1", clear.code());
      assertEquals(first.condition(), clear.condition());
      summary("Warning", "X2");

      machine.condition("Unavailable", "X2", "Probe disconnected");
      var disabled = device.next();
      assertEquals("Probe disconnected", disabled.message());
      assertEquals(second.condition(), disabled.condition());
      assertEquals("X2", disabled.code());
      assertEquals(false, disabled.retained());
      assertEquals(StatusCodes.Bad_NotConnected, disabled.quality().value());
      eventually(
          () ->
              assertEquals(
                  StatusCodes.Bad_NotConnected,
                  ua.value(ua.id(ALARM + "/property/State")).statusCode().value()));

      machine.condition("Warning", "X2", "Still low");
      assertEquals(second.condition(), condition(route, machine, "Still low", 500).condition());
      machine.step("offline");
      var lost = device.next();
      assertEquals(second.condition(), lost.condition());
      assertEquals(StatusCodes.Bad_NoCommunication, lost.quality().value());
      assertEquals(false, lost.retained());
      machine.step("online");
      assertEquals(second.condition(), condition(route, machine, "Still low", 500).condition());
      summary("Warning", "X2");
    }
  }

  private Mill.Machine machine() throws Exception {
    var machine = mill.machine("events");
    gateway.create("Events", machine.url());
    gateway.awaitStatus("Events", "Connected");
    summary("Normal");
    return machine;
  }

  private EventStream.Event condition(
      List<EventStream> routes, Mill.Machine machine, String text, int severity) throws Exception {
    var event = routes.get(0).next();
    for (int i = 1; i < routes.size(); i++) assertEquals(event, routes.get(i).next());
    assertTrue(eventIds.add(event.id()), event::toString);
    assertEquals(ua.model(4326), event.type());
    assertEquals(ua.id(ALARM), event.source());
    assertEquals("temp", event.item());
    assertEquals(new DateTime(machine.sourceTime()), event.time());
    assertEquals(text, event.message());
    assertEquals(severity, event.severity());
    assertEquals(severity > 0, event.retained());
    assertEquals(severity > 0 ? "Active" : "Inactive", event.state());
    assertEquals(StatusCode.GOOD, event.quality());
    return event;
  }

  private void summary(String state, String... codes) throws Exception {
    eventually(
        () -> {
          assertEquals(state, ua.read(ua.id(ALARM + "/property/State")));
          var active =
              assertInstanceOf(String[].class, ua.read(ua.id(ALARM + "/property/ActiveCodes")));
          assertEquals(Set.of(codes), Set.of(active));
        });
  }
}
