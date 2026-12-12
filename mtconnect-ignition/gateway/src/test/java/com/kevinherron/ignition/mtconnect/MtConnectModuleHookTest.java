package com.kevinherron.ignition.mtconnect;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.inductiveautomation.ignition.gateway.config.ExtensionPointConfig;
import com.inductiveautomation.ignition.gateway.model.GatewayContext;
import com.inductiveautomation.ignition.gateway.opcua.OpcUaModule;
import com.inductiveautomation.ignition.gateway.opcua.server.AccessControlConfig;
import com.inductiveautomation.ignition.gateway.opcua.server.IgnitionOpcUaServer;
import com.inductiveautomation.ignition.gateway.opcua.server.api.Device;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceContext;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceProfileConfig;
import com.inductiveautomation.ignition.gateway.opcua.server.api.OpcUa;
import com.inductiveautomation.ignition.gateway.opcua.server.api.RolePermissionMapping;
import com.kevinherron.opcua.mtconnect.MtConnectBinding;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.nodes.UaMethodNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

class MtConnectModuleHookTest {
  @TempDir Path directory;
  private static final NodeId DEVICES = new NodeId(1, "Devices/Factory");

  @Test
  void managesDevicesAcrossGatewayStartupEditsAndServerRestarts() throws Exception {
    var module = mock(OpcUaModule.class);
    var hook = new MtConnectModuleHook(module);
    var extension =
        assertInstanceOf(MtConnectDeviceExtensionPoint.class, hook.getExtensionPoints().get(0));
    assertSame(extension, hook.getExtensionPoints().get(0));

    var first = newServer();
    var second = newServer();
    var initial = host(first);
    var replacement = host(second);
    when(module.getServer()).thenReturn(initial);

    try {
      var context = mock(GatewayContext.class);
      hook.setup(context);
      assertEquals("MTConnect Agent", extension.name(Locale.US));
      var listener = ArgumentCaptor.forClass(OpcUaModule.ServerRestartListener.class);
      verify(module).addServerRestartListener(listener.capture());

      var device = device(extension, first, "Mill A", 100);
      device.startup();
      assertEquals("Connecting", device.getStatus());
      var folder = id(first, "agent/Mill%20A");
      var manager = first.getAddressSpaceManager();
      assertTrue(manager.getManagedNode(folder).isEmpty());

      first.startup().get();
      hook.startup(null);
      assertTrue(manager.getManagedNode(folder).isPresent());
      assertTrue(
          manager.getManagedReferences(DEVICES).stream()
              .anyMatch(ref -> ref.getTargetNodeId().equals(folder.expanded())));
      assertFalse(extension.healthCheck(device, "Mill A").isHealthy());
      assertReadPermissions(first);

      var other = device(extension, first, "Lathe", 50);
      other.startup();
      var lathe = manager.getManagedNode(id(first, "agent/Lathe")).orElseThrow();
      device.shutdown();
      assertTrue(manager.getManagedNode(folder).isEmpty());
      assertTrue(
          manager.getManagedReferences(DEVICES).stream()
              .noneMatch(ref -> ref.getTargetNodeId().equals(folder.expanded())));
      var edited = device(extension, first, "Mill A", 250);
      edited.startup();
      device.shutdown();
      assertTrue(manager.getManagedNode(folder).isPresent());
      assertSame(lathe, manager.getManagedNode(lathe.getNodeId()).orElseThrow());

      var monitored = mock(DataItem.class);
      var connected = id(first, "agent/Mill%20A/property/Connected");
      when(monitored.getReadValueId())
          .thenReturn(new ReadValueId(connected, AttributeId.Value.uid(), null, null));
      when(monitored.getTimestampsToReturn()).thenReturn(TimestampsToReturn.Both);
      when(monitored.isSamplingEnabled()).thenReturn(true);
      manager.onDataItemsCreated(List.of(monitored));

      // DeviceManager stops the old devices, then starts replacements before notifying listeners.
      edited.shutdown();
      other.shutdown();
      first.shutdown().get();
      clearInvocations(monitored);
      when(module.getServer()).thenReturn(replacement);
      var restarted = device(extension, second, "Mill A", 250);
      restarted.startup();
      assertEquals("Connecting", restarted.getStatus());
      assertTrue(second.getAddressSpaceManager().getManagedNode(folder).isEmpty());

      second.startup().get();
      var refresh =
          (UaMethodNode)
              second
                  .getAddressSpaceManager()
                  .getManagedNode(NodeIds.ConditionType_ConditionRefresh)
                  .orElseThrow();
      var handler = refresh.getInvocationHandler();
      listener.getValue().onServerRestart(replacement);
      listener.getValue().onServerRestart(initial);
      assertTrue(second.getAddressSpaceManager().getManagedNode(folder).isPresent());
      assertSame(handler, refresh.getInvocationHandler());
      verify(monitored, atLeastOnce())
          .setValue(argThat(v -> Boolean.FALSE.equals(v.value().value())));

      hook.shutdown();
      verify(module).removeServerRestartListener(same(listener.getValue()));
      assertTrue(OpcUa.SHARED_EXECUTOR.submit(() -> true).get(5, TimeUnit.SECONDS));
      assertTrue(
          OpcUa.SHARED_SCHEDULED_EXECUTOR
              .schedule(() -> true, 0, TimeUnit.SECONDS)
              .get(5, TimeUnit.SECONDS));
      listener.getValue().onServerRestart(replacement);
      assertTrue(second.getAddressSpaceManager().getManagedNode(folder).isEmpty());
      assertTrue(second.getEventFactory().isRunning());
      assertEquals("Stopped", restarted.getStatus());
      restarted.shutdown();
    } finally {
      hook.shutdown();
      first.shutdown().get();
      if (second.getEventFactory().isRunning()) second.shutdown().get();
    }
  }

  @Test
  void followsGatewayDefaultsOnExistingNodesAndAfterRestart() throws Exception {
    var module = mock(OpcUaModule.class);
    var executor = mock(ScheduledExecutorService.class);
    var hook = new MtConnectModuleHook(module, executor);
    var extension =
        assertInstanceOf(MtConnectDeviceExtensionPoint.class, hook.getExtensionPoints().get(0));
    var first = newServer();
    var second = newServer();
    var initial = host(first);
    var replacement = host(second);
    when(module.getServer()).thenReturn(initial);

    when(module.getAccessControlConfig()).thenReturn(new AccessControlConfig());
    var context = mock(GatewayContext.class);
    var check = ArgumentCaptor.forClass(Runnable.class);
    var task = mock(ScheduledFuture.class);
    doReturn(task)
        .when(executor)
        .scheduleWithFixedDelay(check.capture(), eq(1L), eq(1L), eq(TimeUnit.SECONDS));
    try {
      hook.setup(context);
      var listener = ArgumentCaptor.forClass(OpcUaModule.ServerRestartListener.class);
      verify(module).addServerRestartListener(listener.capture());
      first.startup().get();
      hook.startup(null);
      device(extension, first, "Mill A", 100).startup();
      device(extension, first, "Lathe", 100, List.of()).startup();
      assertChangingDefaults(first, module, check.getValue());

      first.shutdown().get();
      second.startup().get();
      when(module.getServer()).thenReturn(replacement);
      listener.getValue().onServerRestart(replacement);
      assertChangingDefaults(second, module, check.getValue());
    } finally {
      hook.shutdown();
      first.shutdown().get();
      if (second.getEventFactory().isRunning()) second.shutdown().get();
    }
    verify(task).cancel(false);
    clearInvocations(module);
    check.getValue().run();
    verifyNoInteractions(module);
  }

  private void assertChangingDefaults(OpcUaServer server, OpcUaModule module, Runnable check) {
    var manager = server.getAddressSpaceManager();
    var schema = id(server, "agent/Lathe/property/SchemaVersion");
    var node = assertInstanceOf(UaVariableNode.class, manager.getManagedNode(schema).orElseThrow());
    var filters = node.getFilterChain();
    var permissions =
        filters.getFilters().stream()
            .filter(DevicePermissions.class::isInstance)
            .map(DevicePermissions.class::cast)
            .findFirst()
            .orElseThrow();

    var anonymous = mock(Session.class);
    var operator = mock(Session.class);
    when(anonymous.getRoleIds()).thenReturn(Optional.of(List.of(NodeIds.WellKnownRole_Anonymous)));
    when(operator.getRoleIds()).thenReturn(Optional.of(List.of(NodeIds.WellKnownRole_Operator)));

    var item = mock(DataItem.class);
    when(item.getSession()).thenReturn(anonymous);
    when(item.getReadValueId())
        .thenReturn(new ReadValueId(schema, AttributeId.Value.uid(), null, null));
    when(item.getSamplingInterval()).thenReturn(0.0);
    when(item.getTimestampsToReturn()).thenReturn(TimestampsToReturn.Both);
    when(item.isSamplingEnabled()).thenReturn(true);

    var periodic = mock(DataItem.class);
    when(periodic.getSession()).thenReturn(anonymous);
    when(periodic.getReadValueId())
        .thenReturn(new ReadValueId(schema, AttributeId.Value.uid(), null, null));
    when(periodic.getSamplingInterval()).thenReturn(25.0);
    when(periodic.getTimestampsToReturn()).thenReturn(TimestampsToReturn.Both);
    when(periodic.isSamplingEnabled()).thenReturn(true);
    manager.onDataItemsCreated(List.of(item, periodic));

    node.setValue(new DataValue(new Variant("2.0")));
    verify(periodic, timeout(1000)).setValue(argThat(v -> "2.0".equals(v.value().value())));
    var shared =
        new AccessControlConfig(
            List.of(
                new RolePermissionMapping("Anonymous", List.of("Read")),
                new RolePermissionMapping("AuthenticatedUser", List.of("Read"))),
            List.of(),
            Map.of());
    var restricted =
        new AccessControlConfig(
            List.of(new RolePermissionMapping("Operator", List.of("Read"))), List.of(), Map.of());

    for (var config : List.of(shared, restricted, shared)) {
      when(module.getAccessControlConfig()).thenReturn(config);
      boolean readable = config == shared;
      long expected = readable ? StatusCode.GOOD.value() : StatusCodes.Bad_UserAccessDenied;

      // A static item must reflect an edit even if it receives no new MTConnect reading.
      clearInvocations(item, periodic);
      check.run();
      verify(item).setValue(argThat(value -> value.statusCode().value() == expected));
      verify(periodic, timeout(1000))
          .setValue(argThat(value -> value.statusCode().value() == expected));
      clearInvocations(item, periodic);
      check.run();
      verify(item, never()).setValue(any());

      // A local write also consults the current permissions.
      clearInvocations(item, periodic);
      node.setValue(new DataValue(new Variant("2.8")));
      verify(item).setValue(argThat(value -> value.statusCode().value() == expected));
      verify(periodic, timeout(1000))
          .setValue(argThat(value -> value.statusCode().value() == expected));

      var rolePermsFirst = filters.getAttribute(anonymous, node, AttributeId.RolePermissions);
      var rolePermsSecond = filters.getAttribute(anonymous, node, AttributeId.RolePermissions);
      assertSame(rolePermsFirst, rolePermsSecond);

      var read = (DataValue) filters.getAttribute(anonymous, node, AttributeId.Value);
      assertEquals(expected, read.statusCode().value());
      assertEquals(readable, permissions.allowEvents(Optional.of(anonymous)));
      assertEquals(!readable, permissions.allowEvents(Optional.of(operator)));
      assertEquals(readable, permissions.allowEvents(Optional.empty()));
      assertReadPermissions(server); // Mill A has explicit Operator permissions.
    }
    manager.onDataItemsDeleted(List.of(item, periodic));
  }

  @Test
  void publishesRestrictedEventsOnlyToAuthorizedSubtreeSubscribers() {
    var session = mock(Session.class);
    var restricted =
        new DevicePermissions(
            List.of(new RolePermissionMapping("Operator", List.of("Read"))), List::of);
    assertFalse(restricted.allowEvents(Optional.empty()));
    when(session.getRoleIds()).thenReturn(Optional.of(List.of(NodeIds.WellKnownRole_Anonymous)));
    assertFalse(restricted.allowEvents(Optional.of(session)));
    when(session.getRoleIds()).thenReturn(Optional.of(List.of(NodeIds.WellKnownRole_Operator)));
    assertTrue(restricted.allowEvents(Optional.of(session)));

    var anonymous = new RolePermissionMapping("Anonymous", List.of("Read"));
    var authenticated = new RolePermissionMapping("AuthenticatedUser", List.of("Read"));
    for (var role : List.of(anonymous, authenticated)) {
      var singleRole = new DevicePermissions(List.of(), () -> List.of(role));
      assertFalse(singleRole.allowEvents(Optional.empty()));
    }
    var shared = new DevicePermissions(List.of(anonymous, authenticated), List::of);
    assertTrue(shared.allowEvents(Optional.empty()));
  }

  private void assertReadPermissions(OpcUaServer server) {
    var node =
        server
            .getAddressSpaceManager()
            .getManagedNode(id(server, "agent/Mill%20A/property/Connected"))
            .orElseThrow();
    var session = mock(Session.class);
    when(session.getRoleIds()).thenReturn(Optional.of(List.of(NodeIds.WellKnownRole_Anonymous)));
    var filter = node.getFilterChain();
    var denied = (DataValue) filter.getAttribute(session, node, AttributeId.Value);
    assertEquals(StatusCodes.Bad_UserAccessDenied, denied.statusCode().value());

    when(session.getRoleIds()).thenReturn(Optional.of(List.of(NodeIds.WellKnownRole_Operator)));
    var allowed = (DataValue) filter.getAttribute(session, node, AttributeId.Value);
    assertTrue(allowed.statusCode().isGood());
    assertEquals(false, allowed.value().value());
  }

  private static Device device(
      MtConnectDeviceExtensionPoint extension, OpcUaServer server, String name, int interval) {
    var mapping = new RolePermissionMapping("Operator", List.of("Browse", "Read"));
    return device(extension, server, name, interval, List.of(mapping));
  }

  private static Device device(
      MtConnectDeviceExtensionPoint extension,
      OpcUaServer server,
      String name,
      int interval,
      List<RolePermissionMapping> mappings) {
    var context = mock(DeviceContext.class);
    when(context.getServer()).thenReturn(server);
    when(context.getRootNodeId()).thenReturn(DEVICES);
    when(context.getName()).thenReturn(name);
    var profile = new DeviceProfileConfig(extension.typeId(), "Factory", mappings);
    var config = new MtConnectDeviceConfig("http://127.0.0.1:1/", null, interval, 200, 4096);
    return extension.createDevice(context, new ExtensionPointConfig<>(profile, config));
  }

  private static NodeId id(OpcUaServer server, String path) {
    var index = server.getNamespaceTable().getIndex(MtConnectBinding.NAMESPACE_URI);
    assertNotNull(index, MtConnectBinding.NAMESPACE_URI);
    return new NodeId(index, path);
  }

  private static IgnitionOpcUaServer host(OpcUaServer server) {
    var host = mock(IgnitionOpcUaServer.class);
    when(host.getServer()).thenReturn(server);
    return host;
  }

  private OpcUaServer newServer() {
    var config =
        OpcUaServerConfig.builder()
            .setCertificateManager(
                new DefaultCertificateManager(
                    new FileBasedCertificateQuarantine(directory.toFile())))
            .setEndpoints(
                Set.of(
                    EndpointConfig.newBuilder().setBindAddress("127.0.0.1").setBindPort(0).build()))
            .build();
    var server =
        new OpcUaServer(
            config,
            profile -> new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()));
    server.getNamespaceTable().add("urn:test:exposed-tags");
    return server;
  }
}
