package com.kevinherron.ignition.mtconnect;

import com.inductiveautomation.ignition.gateway.opcua.server.api.RolePermissionMapping;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilter;
import org.eclipse.milo.opcua.sdk.server.nodes.filters.AttributeFilterContext;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.structured.RolePermissionType;

/**
 * Ignition applies device permissions only to addresses in its own namespace. Supply the same role
 * attributes to Milo for nodes in the companion instance namespace. Never grant writes.
 */
final class DevicePermissions implements AttributeFilter {
  private static final DataValue BAD_USER_ACCESS_DENIED =
      new DataValue(StatusCodes.Bad_UserAccessDenied);
  private static final RolePermissionType[] EMPTY_ROLE_PERMISSIONS = new RolePermissionType[0];

  private final CompiledPermissions fixed;
  private final Supplier<List<RolePermissionMapping>> mappings;
  private volatile CompiledPermissions cached;

  DevicePermissions(
      List<RolePermissionMapping> configured, Supplier<List<RolePermissionMapping>> defaults) {
    if (configured == null || configured.isEmpty()) {
      // Gateway defaults can change while this device is running.
      fixed = null;
      mappings = defaults;
    } else {
      fixed = CompiledPermissions.compile(List.copyOf(configured));
      mappings = null;
    }
  }

  private CompiledPermissions compiled() {
    if (fixed != null) {
      return fixed;
    }

    List<RolePermissionMapping> list = mappings.get();
    if (list == null) {
      list = List.of();
    }

    CompiledPermissions current = cached;
    if (current != null && (current.source == list || current.source.equals(list))) {
      return current;
    }

    CompiledPermissions updated = CompiledPermissions.compile(list);
    cached = updated;
    return updated;
  }

  private static boolean hasReadAccess(Session session, CompiledPermissions permissions) {
    if (permissions.readableRoles.isEmpty()) {
      return false;
    }

    Optional<List<NodeId>> roleIds = session.getRoleIds();
    if (roleIds.isEmpty()) {
      return false;
    }

    List<NodeId> roles = roleIds.get();
    for (int i = 0, size = roles.size(); i < size; i++) {
      if (permissions.readableRoles.contains(roles.get(i))) {
        return true;
      }
    }
    return false;
  }

  private static RolePermissionType[] userRolePermissions(
      Session session, CompiledPermissions permissions) {
    RolePermissionType[] all = permissions.all;
    if (all.length == 0) {
      return EMPTY_ROLE_PERMISSIONS;
    }

    Optional<List<NodeId>> roleIds = session.getRoleIds();
    if (roleIds.isEmpty()) {
      return EMPTY_ROLE_PERMISSIONS;
    }

    List<NodeId> roles = roleIds.get();
    if (roles.isEmpty()) {
      return EMPTY_ROLE_PERMISSIONS;
    }

    int count = 0;
    for (int i = 0; i < all.length; i++) {
      if (containsRole(roles, all[i].getRoleId())) {
        count++;
      }
    }
    if (count == 0) {
      return EMPTY_ROLE_PERMISSIONS;
    }
    if (count == all.length) {
      return all;
    }

    RolePermissionType[] matched = new RolePermissionType[count];
    int index = 0;
    for (int i = 0; i < all.length; i++) {
      RolePermissionType permission = all[i];
      if (containsRole(roles, permission.getRoleId())) {
        matched[index++] = permission;
      }
    }
    return matched;
  }

  private static boolean containsRole(List<NodeId> roles, NodeId roleId) {
    for (int i = 0, size = roles.size(); i < size; i++) {
      if (Objects.equals(roleId, roles.get(i))) {
        return true;
      }
    }
    return false;
  }

  boolean allowEvents(Optional<Session> session) {
    CompiledPermissions permissions = compiled();
    if (session.isEmpty()) {
      // The server notifier fans out to every session. Ignition assigns one of these two roles
      // to each client. Restricted events are available directly on the authorized subtree.
      return permissions.allowServerWideEvents;
    }
    return hasReadAccess(session.get(), permissions);
  }

  @Override
  public Object getAttribute(AttributeFilterContext ctx, AttributeId attribute) {
    if (attribute == AttributeId.RolePermissions) {
      return compiled().all;
    }

    if (attribute == AttributeId.Value
        || attribute == AttributeId.UserAccessLevel
        || attribute == AttributeId.UserRolePermissions) {
      Optional<Session> session = ctx.getSession();
      if (session.isPresent()) {
        CompiledPermissions permissions = compiled();
        if (attribute == AttributeId.UserRolePermissions) {
          return userRolePermissions(session.get(), permissions);
        }
        if (!hasReadAccess(session.get(), permissions)) {
          // Sampling can read directly from the namespace without a service-level access check.
          return attribute == AttributeId.Value ? BAD_USER_ACCESS_DENIED : UByte.MIN;
        }
      }
    }

    return ctx.getAttribute(attribute);
  }

  private record CompiledPermissions(
      List<RolePermissionMapping> source,
      RolePermissionType[] all,
      Set<NodeId> readableRoles,
      boolean allowServerWideEvents) {

    static CompiledPermissions compile(List<RolePermissionMapping> mappings) {
      int size = mappings.size();
      if (size == 0) {
        return new CompiledPermissions(mappings, EMPTY_ROLE_PERMISSIONS, Set.of(), false);
      }

      RolePermissionType[] all = new RolePermissionType[size];
      Set<NodeId> readable = new HashSet<>();
      for (int i = 0; i < size; i++) {
        RolePermissionType permission = mappings.get(i).toRolePermissionType();
        all[i] = permission;
        if (permission.getPermissions().getRead()) {
          readable.add(permission.getRoleId());
        }
      }

      Set<NodeId> readableRoles = Set.copyOf(readable);
      boolean allowServerWideEvents =
          readableRoles.contains(NodeIds.WellKnownRole_Anonymous)
              && readableRoles.contains(NodeIds.WellKnownRole_AuthenticatedUser);
      return new CompiledPermissions(mappings, all, readableRoles, allowServerWideEvents);
    }
  }
}
