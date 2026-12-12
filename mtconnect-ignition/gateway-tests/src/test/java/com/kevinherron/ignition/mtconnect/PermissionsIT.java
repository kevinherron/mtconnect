package com.kevinherron.ignition.mtconnect;

import static com.kevinherron.ignition.mtconnect.Gateway.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.eclipse.milo.opcua.sdk.client.subscriptions.MonitoredItemSynchronizationException;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.junit.jupiter.api.Test;

class PermissionsIT extends GatewayTest {
  @Test
  void authenticatedAndAnonymousReadersFollowDifferentDeviceGrants() throws Exception {
    var source = mill.machine("restricted");
    var resource = configuration("Members", source.url());
    resource
        .withObject("/config/profile")
        .set("rolePermissionMappings", grant("AuthenticatedUser"));
    gateway.create(resource);
    gateway.awaitStatus("Members", "Connected");
    // The axis excludes the machine's MESSAGE replayed on each fresh snapshot.
    var axis = ua.id("agent/Members/device/mill-01/component/x");
    var position = ua.id("agent/Members/device/mill-01/item/xpos");
    try (var access = commissionedUser();
        var member = Ua.connect(gateway, SecurityPolicy.Basic256Sha256);
        var watch = member.watch(position, 0);
        var restricted = new EventStream(member, axis);
        var publicEvents = new EventStream(ua, axis)) {
      assertEquals(125.25, member.read(position));
      member.readOnly(position, 999.0);
      assertEquals(StatusCodes.Bad_UserAccessDenied, ua.value(position).statusCode().value());
      // Milo rejects creation for a restricted Value. Event items are filtered at delivery.
      var denied =
          assertThrows(MonitoredItemSynchronizationException.class, () -> ua.watch(position, 0));
      assertEquals(1, denied.getCreateResults().size());
      assertEquals(
          StatusCodes.Bad_UserAccessDenied,
          denied.getCreateResults().get(0).operationResult().orElseThrow().value());
      watch.good(125.25);
      source.position("123.25");
      watch.good(123.25);
      source.condition("Warning", "M0", "Private");
      assertEquals("Private", restricted.next().message());
      source.condition("Normal", "", "Clear private");
      assertEquals(false, restricted.next().retained());

      setDeviceGrant("Members", "Anonymous");
      watch.bad(StatusCodes.Bad_UserAccessDenied);
      assertEquals(StatusCodes.Bad_UserAccessDenied, member.value(position).statusCode().value());
      assertEquals(123.25, ua.read(position));
      source.position("111");
      eventually(() -> assertEquals(111.0, ua.read(position)));
      source.condition("Warning", "A1", "Anonymous only");
      // The original anonymous item must begin with A1, with no earlier private messages.
      assertEquals("Anonymous only", publicEvents.next().message());
      // A codeless clear ends A1 and contributes no activation to the next /current.
      source.condition("Normal", "", "OK");
      assertEquals(false, publicEvents.next().retained());
      source.position("112");
      eventually(() -> assertEquals(112.0, ua.read(position)));
      setDeviceGrant("Members", "AuthenticatedUser");
      var restored = watch.await(v -> v.statusCode().isGood(), "first authorized value");
      assertEquals(112.0, restored.value().value(), "The restricted intermediate value leaked");
      assertEquals(StatusCodes.Bad_UserAccessDenied, ua.value(position).statusCode().value());
      source.condition("Warning", "M1", "Members only");
      // The original session must receive neither of the two restricted events above.
      assertEquals("Members only", restricted.next().message());
    }
  }

  private void setDeviceGrant(String name, String role) throws Exception {
    var device = gateway.device(name);
    device.withObject("/config/profile").set("rolePermissionMappings", grant(role));
    gateway.update(device);
    gateway.awaitStatus(name, "Connected");
  }

  @Test
  void defaultPermissionsReevaluateDuringSamplingAndEventDeliveryAcrossServerReplacement()
      throws Exception {
    var inherited = mill.machine("inherited");
    var explicit = mill.machine("explicit");
    gateway.create("Inherited", inherited.url());
    var custom = configuration("Explicit", explicit.url());
    custom.withObject("/config/profile").set("rolePermissionMappings", grant("Anonymous"));
    gateway.create(custom);
    for (int generation = 1; generation <= 2; generation++) {
      if (generation == 2) replaceOpcUaServer();
      gateway.awaitStatus("Inherited", "Connected");
      gateway.awaitStatus("Explicit", "Connected");
      double original = generation == 1 ? 125.25 : 51.0;
      checkDefaults(inherited, explicit, generation, original);
    }
  }

  private void checkDefaults(
      Mill.Machine inherited, Mill.Machine explicit, int step, double original) throws Exception {
    String root = "agent/Inherited/device/mill-01";
    var position = ua.id(root + "/item/xpos");
    var override = ua.id("agent/Explicit/device/mill-01/item/xpos");
    var connected = ua.id("agent/Inherited/property/Connected");
    try (var access = commissionedUser();
        var member = Ua.connect(gateway, SecurityPolicy.Basic256Sha256);
        var memberEvents = new EventStream(member, ua.id(root));
        var changes = ua.watch(position, 0);
        var periodic = ua.watch(position, 200);
        var status = ua.watch(connected, 0);
        var control = ua.watch(override, 0);
        var server = new EventStream(ua, NodeIds.Server);
        var subtree = new EventStream(ua, ua.id(root));
        var anonymousOnly = new EventStream(ua, ua.id("agent/Explicit/device/mill-01"))) {
      changes.good(original);
      periodic.good(original);
      status.good(true);
      control.good(step == 1 ? 125.25 : 61.0);
      try (var defaults = gateway.restrictDefaultReadAccessTo("AuthenticatedUser")) {
        eventually(
            () -> {
              for (var id :
                  List.of(
                      position,
                      connected,
                      ua.id("agent/Inherited/asset/EM-12/LifeCycle/ToolLife/MINUTES"))) {
                assertEquals(
                    StatusCodes.Bad_UserAccessDenied,
                    ua.value(id).statusCode().value(),
                    id::toString);
              }
            });
        inherited.position("44");
        for (var watch : List.of(changes, periodic, status)) {
          var denied = watch.next();
          assertEquals(
              StatusCodes.Bad_UserAccessDenied, denied.statusCode().value(), denied::toString);
          assertNull(denied.value().value());
        }
        assertEquals(0, ((Number) ua.attribute(position, AttributeId.UserAccessLevel)).intValue());
        explicit.position(Integer.toString(60 + step));
        control.good(60.0 + step);
        assertEquals(60.0 + step, ua.read(override));

        inherited.condition("Warning", "Z1", "Restricted");
        explicit.condition("Warning", "E1", "Anonymous subtree only");
        assertEquals("Anonymous subtree only", anonymousOnly.next().message());
        // Delivery to each authorized subtree confirms processing under the restricted defaults.
        assertEquals("Restricted", memberEvents.next().message());
        assertEquals(44.0, member.read(position));
        assertEquals(StatusCodes.Bad_UserAccessDenied, member.value(override).statusCode().value());
      }
      eventually(() -> assertEquals(44.0, ua.read(position)));
      // Without a new point, the original zero-rate item must leave Bad_UserAccessDenied.
      changes.good(44.0);
      status.good(true);
      inherited.position(Integer.toString(50 + step));
      changes.good(50.0 + step);
      periodic.good(50.0 + step);
      assertEquals(true, ua.read(connected));
      // The next delivered event is a positive barrier for both denied messages.
      inherited.condition("Fault", "Z1", "Public again");
      var allowed = subtree.next();
      assertEquals("Public again", allowed.message());
      assertEquals(allowed, server.next());
      assertEquals(allowed, memberEvents.next());
    }
  }

  // The 8.3 image provisions the supplied one-use administrator in its temporary internal source
  // when security properties are preconfigured. Keep the built-in OPC connection's source in place.
  private AutoCloseable commissionedUser() throws Exception {
    String type = "ignition/user-source";
    String path = "/resources/find/" + type + "/opcua-module";
    var source = (ObjectNode) gateway.api("GET", path, null);
    var initial = source.required("config").deepCopy();
    source.withObject("/config/profile").put("failoverMode", "SOFT").put("failoverProfile", "temp");
    gateway.save("PUT", type, source);
    return () -> {
      var current = (ObjectNode) gateway.api("GET", path, null);
      current.set("config", initial);
      gateway.save("PUT", type, current);
    };
  }
}
