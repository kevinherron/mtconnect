package com.kevinherron.ignition.mtconnect;

import com.inductiveautomation.ignition.gateway.opcua.server.api.RolePermissionMapping;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilter;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;

/**
 * Ignition applies device permissions only to addresses in its own namespace. Supply the same role
 * attributes to Milo for nodes in the companion instance namespace. Never grant writes.
 */
final class DevicePermissions implements AttributeFilter {
  private final Supplier<List<RolePermissionMapping>> mappings;

  DevicePermissions(
      List<RolePermissionMapping> configured, Supplier<List<RolePermissionMapping>> defaults) {
    if (configured == null || configured.isEmpty()) {
      // Gateway defaults can change while this device is running.
      mappings = defaults;
    } else {
      var overrides = List.copyOf(configured);
      mappings = () -> overrides;
    }
  }

  private Stream<RolePermissionType> permissions() {
    return mappings.get().stream().map(RolePermissionMapping::toRolePermissionType);
  }

  private Stream<RolePermissionType> granted(Session session) {
    var roles = session.getRoleIds().orElse(List.of());
    return permissions().filter(permission -> roles.contains(permission.getRoleId()));
  }

  boolean allowEvents(Optional<Session> session) {
    if (session.isPresent()) {
      return granted(session.get()).anyMatch(permission -> permission.getPermissions().getRead());
    }
    // The server notifier fans out to every session. Ignition assigns one of these two roles
    // to each client. Restricted events are available directly on the authorized subtree.
    var readable =
        permissions()
            .filter(permission -> permission.getPermissions().getRead())
            .map(RolePermissionType::getRoleId)
            .toList();
    return readable.contains(NodeIds.WellKnownRole_Anonymous)
        && readable.contains(NodeIds.WellKnownRole_AuthenticatedUser);
  }

  @Override
  public Object getAttribute(AttributeFilterContext ctx, AttributeId attribute) {
    if (attribute == AttributeId.RolePermissions) {
      return permissions().toArray(RolePermissionType[]::new);
    }

    if (ctx.getSession().isPresent()
        && (attribute == AttributeId.UserRolePermissions
            || attribute == AttributeId.UserAccessLevel
            || attribute == AttributeId.Value)) {
      var granted = granted(ctx.getSession().orElseThrow());
      if (attribute == AttributeId.UserRolePermissions) {
        return granted.toArray(RolePermissionType[]::new);
      }
      if (granted.noneMatch(permission -> permission.getPermissions().getRead())) {
        // Sampling can read directly from the namespace without a service-level access check.
        return attribute == AttributeId.Value
            ? new DataValue(StatusCodes.Bad_UserAccessDenied)
            : UByte.MIN;
      }
    }

    return ctx.getAttribute(attribute);
  }
}
