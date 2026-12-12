package com.kevinherron.ignition.mtconnect;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.inductiveautomation.ignition.gateway.opcua.server.api.RolePermissionMapping;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;
import org.junit.jupiter.api.Test;

class DevicePermissionsTest {

  @Test
  void cachesCompiledDefaultsAcrossRepeatedLookupsAndInvalidatesOnChange() {
    var initial =
        List.of(
            new RolePermissionMapping("Anonymous", List.of("Browse", "Read")),
            new RolePermissionMapping("AuthenticatedUser", List.of("Browse", "Read")));
    var current = new AtomicReference<>(initial);
    var permissions = new DevicePermissions(List.of(), current::get);

    var ctx = mock(AttributeFilterContext.class);
    var first = (RolePermissionType[]) permissions.getAttribute(ctx, AttributeId.RolePermissions);
    var second = (RolePermissionType[]) permissions.getAttribute(ctx, AttributeId.RolePermissions);
    assertSame(first, second);
    assertEquals(2, first.length);
    verify(ctx, never()).getSession();

    // A distinct list instance with equal mappings still reuses the compiled snapshot.
    current.set(new ArrayList<>(initial));
    var equalList =
        (RolePermissionType[]) permissions.getAttribute(ctx, AttributeId.RolePermissions);
    assertSame(first, equalList);

    var anonymous = session(NodeIds.WellKnownRole_Anonymous);
    var operator = session(NodeIds.WellKnownRole_Operator);
    assertTrue(permissions.allowEvents(Optional.empty()));
    assertTrue(permissions.allowEvents(Optional.of(anonymous)));
    assertFalse(permissions.allowEvents(Optional.of(operator)));

    // Swapping to different defaults recompiles immediately.
    current.set(List.of(new RolePermissionMapping("Operator", List.of("Read"))));
    var updated = (RolePermissionType[]) permissions.getAttribute(ctx, AttributeId.RolePermissions);
    assertNotSame(first, updated);
    assertEquals(1, updated.length);
    assertEquals(NodeIds.WellKnownRole_Operator, updated[0].getRoleId());
    assertFalse(permissions.allowEvents(Optional.empty()));
    assertFalse(permissions.allowEvents(Optional.of(anonymous)));
    assertTrue(permissions.allowEvents(Optional.of(operator)));

    // Empty or null defaults deny all reads and events cleanly.
    current.set(List.of());
    var empty = (RolePermissionType[]) permissions.getAttribute(ctx, AttributeId.RolePermissions);
    assertEquals(0, empty.length);
    assertFalse(permissions.allowEvents(Optional.empty()));
    assertFalse(permissions.allowEvents(Optional.of(operator)));

    current.set(null);
    var fromNull =
        (RolePermissionType[]) permissions.getAttribute(ctx, AttributeId.RolePermissions);
    assertEquals(0, fromNull.length);
    assertFalse(permissions.allowEvents(Optional.of(operator)));
  }

  @Test
  void compilesExplicitOverridesOnceAndIgnoresLaterMutationsAndDefaults() {
    var configured =
        new ArrayList<>(List.of(new RolePermissionMapping("Operator", List.of("Browse", "Read"))));
    var defaultCalls = new AtomicInteger();
    var permissions =
        new DevicePermissions(
            configured,
            () -> {
              defaultCalls.incrementAndGet();
              return List.of(new RolePermissionMapping("Anonymous", List.of("Read")));
            });

    configured.clear();
    configured.add(new RolePermissionMapping("Anonymous", List.of("Read")));

    var ctx = mock(AttributeFilterContext.class);
    var first = (RolePermissionType[]) permissions.getAttribute(ctx, AttributeId.RolePermissions);
    var second = (RolePermissionType[]) permissions.getAttribute(ctx, AttributeId.RolePermissions);
    assertSame(first, second);
    assertEquals(1, first.length);
    assertEquals(NodeIds.WellKnownRole_Operator, first[0].getRoleId());
    assertEquals(0, defaultCalls.get());

    assertTrue(permissions.allowEvents(Optional.of(session(NodeIds.WellKnownRole_Operator))));
    assertFalse(permissions.allowEvents(Optional.of(session(NodeIds.WellKnownRole_Anonymous))));
    assertFalse(permissions.allowEvents(Optional.empty()));
    assertEquals(0, defaultCalls.get());
  }

  @Test
  void enforcesValueAccessLevelUserRolePermissionsAndDelegatesUnrelatedAttributes() {
    var permissions =
        new DevicePermissions(
            List.of(
                new RolePermissionMapping("Operator", List.of("Browse", "Read")),
                new RolePermissionMapping("Observer", List.of("Browse"))),
            List::of);

    var allowedSession = session(NodeIds.WellKnownRole_Anonymous, NodeIds.WellKnownRole_Operator);
    var browseOnlySession = session(NodeIds.WellKnownRole_Observer);
    var deniedSession = session(NodeIds.WellKnownRole_Anonymous);
    var rolelessSession = mock(Session.class);
    when(rolelessSession.getRoleIds()).thenReturn(Optional.empty());

    // Non-permission attributes delegate immediately without consulting the session.
    var browseCtx = mock(AttributeFilterContext.class);
    var browseName = new QualifiedName(1, "Position");
    when(browseCtx.getAttribute(AttributeId.BrowseName)).thenReturn(browseName);
    assertSame(browseName, permissions.getAttribute(browseCtx, AttributeId.BrowseName));
    verify(browseCtx, never()).getSession();

    // Value attribute: allowed delegates, denied returns cached Bad_UserAccessDenied.
    var goodValue = new DataValue(new Variant(12.5));
    assertSame(
        goodValue,
        getAttribute(permissions, Optional.of(allowedSession), AttributeId.Value, goodValue));
    assertSame(
        goodValue, getAttribute(permissions, Optional.empty(), AttributeId.Value, goodValue));

    var deniedByBrowseOnly =
        (DataValue)
            getAttribute(permissions, Optional.of(browseOnlySession), AttributeId.Value, goodValue);
    var deniedByRole =
        (DataValue)
            getAttribute(permissions, Optional.of(deniedSession), AttributeId.Value, goodValue);
    var deniedByNoRoles =
        (DataValue)
            getAttribute(permissions, Optional.of(rolelessSession), AttributeId.Value, goodValue);
    assertEquals(StatusCodes.Bad_UserAccessDenied, deniedByBrowseOnly.statusCode().value());
    assertSame(deniedByBrowseOnly, deniedByRole);
    assertSame(deniedByBrowseOnly, deniedByNoRoles);

    // UserAccessLevel attribute: allowed delegates, denied returns UByte.MIN.
    var readAccess = UByte.valueOf(1);
    assertSame(
        readAccess,
        getAttribute(
            permissions, Optional.of(allowedSession), AttributeId.UserAccessLevel, readAccess));
    assertSame(
        readAccess,
        getAttribute(permissions, Optional.empty(), AttributeId.UserAccessLevel, readAccess));
    assertEquals(
        UByte.MIN,
        getAttribute(
            permissions, Optional.of(browseOnlySession), AttributeId.UserAccessLevel, readAccess));
    assertEquals(
        UByte.MIN,
        getAttribute(
            permissions, Optional.of(deniedSession), AttributeId.UserAccessLevel, readAccess));

    // UserRolePermissions attribute: filters matching roles cleanly without mutating defaults.
    var observerRoles =
        (RolePermissionType[])
            getAttribute(
                permissions, Optional.of(browseOnlySession), AttributeId.UserRolePermissions, null);
    assertEquals(1, observerRoles.length);
    assertEquals(NodeIds.WellKnownRole_Observer, observerRoles[0].getRoleId());

    var noRoles =
        (RolePermissionType[])
            getAttribute(
                permissions, Optional.of(deniedSession), AttributeId.UserRolePermissions, null);
    assertEquals(0, noRoles.length);

    var emptyRoles =
        (RolePermissionType[])
            getAttribute(
                permissions, Optional.of(rolelessSession), AttributeId.UserRolePermissions, null);
    assertSame(noRoles, emptyRoles);

    var bothSession = session(NodeIds.WellKnownRole_Operator, NodeIds.WellKnownRole_Observer);
    var allRoles =
        (RolePermissionType[])
            getAttribute(permissions, Optional.of(bothSession), AttributeId.RolePermissions, null);
    var matchedAll =
        (RolePermissionType[])
            getAttribute(
                permissions, Optional.of(bothSession), AttributeId.UserRolePermissions, null);
    assertSame(allRoles, matchedAll);

    // Events: Browse-only does not grant Read.
    assertTrue(permissions.allowEvents(Optional.of(allowedSession)));
    assertFalse(permissions.allowEvents(Optional.of(browseOnlySession)));
    assertFalse(permissions.allowEvents(Optional.of(deniedSession)));
    assertFalse(permissions.allowEvents(Optional.of(rolelessSession)));
  }

  @Test
  void serverWideEventsRequireReadForBothAnonymousAndAuthenticatedUsers() {
    var browseOnlyAnon =
        new DevicePermissions(
            List.of(
                new RolePermissionMapping("Anonymous", List.of("Browse")),
                new RolePermissionMapping("AuthenticatedUser", List.of("Read"))),
            List::of);
    assertFalse(browseOnlyAnon.allowEvents(Optional.empty()));

    var bothReadable =
        new DevicePermissions(
            List.of(
                new RolePermissionMapping("Anonymous", List.of("Read")),
                new RolePermissionMapping("AuthenticatedUser", List.of("Browse", "Read"))),
            List::of);
    assertTrue(bothReadable.allowEvents(Optional.empty()));
  }

  private static Session session(NodeId... roles) {
    var session = mock(Session.class);
    when(session.getRoleIds()).thenReturn(Optional.of(List.of(roles)));
    return session;
  }

  private static Object getAttribute(
      DevicePermissions permissions,
      Optional<Session> session,
      AttributeId attribute,
      Object fallback) {
    var ctx = mock(AttributeFilterContext.class);
    when(ctx.getSession()).thenReturn(session);
    when(ctx.getAttribute(attribute)).thenReturn(fallback);
    return permissions.getAttribute(ctx, attribute);
  }
}
