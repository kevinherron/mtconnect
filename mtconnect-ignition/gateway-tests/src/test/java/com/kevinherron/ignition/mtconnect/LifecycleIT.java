package com.kevinherron.ignition.mtconnect;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.junit.jupiter.api.Test;

class LifecycleIT extends GatewayTest {
  @Test
  void editsDisableEnableAndRecreationDoNotLeaveStaleNodesOrPollers() throws Exception {
    var old = mill.machine("old");
    var replacement = mill.machine("new");
    replacement.position("12");
    var peer = mill.machine("neighbor");
    gateway.create("Neighbor", peer.url());
    gateway.create("Machine", old.url());
    gateway.awaitStatus("Neighbor", "Connected");
    gateway.awaitStatus("Machine", "Connected");
    var position = position("Machine");
    try (var changes = ua.watch(position, 0);
        var periodic = ua.watch(position, 100);
        var control = ua.watch(position("Neighbor"), 0)) {
      changes.good(125.25);
      periodic.good(125.25);
      control.good(125.25);
      var edit = gateway.device("Machine");
      edit.withObject("/config/settings").put("url", replacement.url()).put("interval", 130);
      edit.withObject("/config/profile").put("browsePath", "Line");
      gateway.update(edit);
      changes.good(12.0);
      periodic.good(12.0);
      assertMachine("Machine", 12.0);
      long retired = old.requests("sample");
      old.position("999");

      // Retain both items from the original URL through every device lifetime.
      for (int cycle = 1; cycle <= 4; cycle++) {
        boolean delete = cycle % 2 == 0;
        if (delete) gateway.delete("Machine");
        else gateway.update(gateway.device("Machine").put("enabled", false));
        changes.bad(StatusCodes.Bad_NodeIdUnknown);
        periodic.bad(StatusCodes.Bad_NodeIdUnknown);
        assertMissing("Machine");
        if (cycle == 1) gateway.awaitWorkers("Neighbor");
        if (!delete) disabled("Machine");

        peer.position(Integer.toString(70 + cycle));
        var live = control.next();
        assertTrue(live.statusCode().isGood(), live.toString());
        assertEquals(70.0 + cycle, live.value().value());
        replacement.position(Integer.toString(20 + cycle));
        if (delete) {
          var resource = Gateway.configuration("Machine", replacement.url());
          resource.withObject("/config/profile").put("browsePath", "Line");
          gateway.create(resource);
        } else gateway.update(gateway.device("Machine").put("enabled", true));
        changes.good(20.0 + cycle);
        periodic.good(20.0 + cycle);
        assertMachine("Machine", 20.0 + cycle);
      }
      gateway.awaitWorkers("Machine", "Neighbor");
      assertEquals(retired, old.requests("sample"), "The old URL is still being polled");
      gateway.rename("Machine", "Renamed");
      changes.bad(StatusCodes.Bad_NodeIdUnknown);
      periodic.bad(StatusCodes.Bad_NodeIdUnknown);
      assertMissing("Machine");
      assertMachine("Renamed", 24.0);
      gateway.awaitWorkers("Renamed", "Neighbor");
      gateway.delete("Renamed");
      gateway.delete("Neighbor");
      gateway.awaitWorkers();
      assertMissing("Renamed");
    }
  }

  @Test
  void fullGatewayRestartPersistsDeviceSettingsAndEncryptedAuthorization() throws Exception {
    var secure = mill.machine("persist");
    var idle = mill.machine("idle");
    var header = "Bearer " + UUID.randomUUID();
    secure.requireAuthorization(header);
    var resource = Gateway.configuration("Persist", secure.httpsUrl());
    resource.withObject("/config/profile").put("browsePath", "Line");
    resource
        .withObject("/config/settings")
        .put("interval", 170)
        .set("authorization", gateway.encrypt(header));
    gateway.create(resource);
    gateway.create(Gateway.configuration("Idle", idle.url()).put("enabled", false));
    assertMachine("Persist", 125.25);
    disabled("Idle");
    var before = gateway.device("Persist").required("config");
    long probes = secure.requests("probe");
    disconnect();
    gateway.restart();
    reconnect();
    assertEquals(before, gateway.device("Persist").required("config"));
    assertMachine("Persist", 125.25);
    assertTrue(secure.requests("probe") > probes);
    assertEquals(0, secure.requests("unauthorized"));
    disabled("Idle");
    assertMissing("Idle");
    gateway.awaitWorkers("Persist");
    assertEquals(0, idle.requests("probe"));
    try (var fresh = ua.watch(position("Persist"), 0)) {
      fresh.good(125.25);
      secure.position("88");
      fresh.good(88.0);
    }
    gateway.update(gateway.device("Idle").put("enabled", true));
    gateway.awaitStatus("Idle", "Connected");
    gateway.awaitWorkers("Persist", "Idle");
    assertEquals(125.25, ua.read(position("Idle")));
  }

  private NodeId position(String name) {
    return ua.id("agent/" + name + "/device/mill-01/item/xpos");
  }

  private void disabled(String name) throws Exception {
    eventually(
        () -> {
          var device = gateway.device(name);
          assertFalse(device.required("enabled").asBoolean());
          var status = device.at("/healthchecks/status/result");
          assertTrue(status.path("healthy").asBoolean(), status::toString);
          assertEquals("Device '" + name + "' is disabled", status.path("message").asText());
        });
  }

  private void assertMachine(String name, double expected) throws Exception {
    gateway.awaitStatus(name, "Connected");
    var agent = ua.child(NodeIds.ObjectsFolder, "MTConnectDevices", name);
    assertEquals(ua.id("agent/" + name), agent);
    assertEquals(agent, ua.child(NodeIds.ObjectsFolder, "Devices", "Line", name));
    assertEquals(
        position(name),
        ua.child(agent, "Mill", "Components", "Axes", "Components", "Linear[X]", "ActualPosition"));
    assertEquals(expected, ua.read(position(name)));
  }

  private void assertMissing(String name) throws Exception {
    eventually(
        () -> {
          assertEquals(
              StatusCodes.Bad_NodeIdUnknown, ua.value(position(name)).statusCode().value());
          var root = ua.child(NodeIds.ObjectsFolder, "MTConnectDevices");
          assertFalse(
              ua.browse(root, NodeIds.HierarchicalReferences).stream()
                  .anyMatch(ref -> name.equals(ref.getBrowseName().getName())));
        });
  }
}
