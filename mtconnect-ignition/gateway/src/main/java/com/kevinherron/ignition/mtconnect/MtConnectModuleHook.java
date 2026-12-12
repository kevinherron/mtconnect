package com.kevinherron.ignition.mtconnect;

import com.inductiveautomation.ignition.common.BundleUtil;
import com.inductiveautomation.ignition.common.licensing.LicenseState;
import com.inductiveautomation.ignition.gateway.model.GatewayContext;
import com.inductiveautomation.ignition.gateway.opcua.OpcUaModule;
import com.inductiveautomation.ignition.gateway.opcua.server.AccessControlConfig;
import com.inductiveautomation.ignition.gateway.opcua.server.IgnitionOpcUaServer;
import com.inductiveautomation.ignition.gateway.opcua.server.api.AbstractDeviceModuleHook;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceExtensionPoint;
import com.inductiveautomation.ignition.gateway.opcua.server.api.OpcUa;
import com.inductiveautomation.ignition.gateway.opcua.server.api.RolePermissionMapping;
import com.kevinherron.mtconnect.PollingService;
import com.kevinherron.mtconnect.core.MtConnectRuntime;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The OPC UA module discovers device types before setup and owns the lifetime of its server. */
public final class MtConnectModuleHook extends AbstractDeviceModuleHook {
  private static final Logger logger = LoggerFactory.getLogger(MtConnectModuleHook.class);
  private static final String BUNDLE = "MtConnect";

  // Keep the config typed as Object so only MtConnectModuleHook references internal OPC UA classes.
  private record CachedDefaults(Object config, List<RolePermissionMapping> mappings) {}

  private final MtConnectRuntime runtime;
  private final ScheduledExecutorService scheduler;
  private final MtConnectDeviceExtensionPoint extension;
  private final OpcUaModule.ServerRestartListener listener = this::serverRestarted;
  private final OpcUaModule opcUa;
  private final AtomicReference<AccessControlConfig> lastAccessControl = new AtomicReference<>();
  private final AtomicReference<CachedDefaults> cachedDefaults = new AtomicReference<>();
  private volatile boolean active;
  private ScheduledFuture<?> permissionCheck;

  public MtConnectModuleHook() {
    this(OpcUaModule.INSTANCE);
  }

  MtConnectModuleHook(OpcUaModule opcUa) {
    this(opcUa, OpcUa.SHARED_SCHEDULED_EXECUTOR);
  }

  MtConnectModuleHook(OpcUaModule opcUa, ScheduledExecutorService scheduler) {
    this.opcUa = opcUa;
    this.scheduler = scheduler;
    runtime = new MtConnectRuntime(OpcUa.SHARED_EXECUTOR, scheduler);
    extension = new MtConnectDeviceExtensionPoint(runtime, this::defaultPermissions);
  }

  private List<RolePermissionMapping> defaultPermissions() {
    AccessControlConfig config = opcUa.getAccessControlConfig();
    if (config == null) {
      return List.of();
    }

    CachedDefaults current = cachedDefaults.get();
    if (current != null && current.config() == config) {
      return current.mappings();
    }

    List<RolePermissionMapping> mappings =
        List.copyOf(config.getDefaultDeviceRolePermissionMappings());
    cachedDefaults.compareAndSet(current, new CachedDefaults(config, mappings));
    return mappings;
  }

  @Override
  protected List<DeviceExtensionPoint<?>> getDeviceExtensionPoints() {
    return List.of(extension);
  }

  @Override
  public synchronized void setup(GatewayContext context) {
    super.setup(context);
    BundleUtil.get().addBundle(BUNDLE, MtConnectModuleHook.class, BUNDLE);
    try {
      opcUa.addServerRestartListener(listener);
      runtime.bind(opcUa.getServer().getServer());
      lastAccessControl.set(opcUa.getAccessControlConfig());
      permissionCheck =
          scheduler.scheduleWithFixedDelay(this::checkPermissions, 1, 1, TimeUnit.SECONDS);
      active = true;
    } catch (RuntimeException | Error failure) {
      shutdown();
      throw failure;
    }
  }

  @Override
  public synchronized void startup(LicenseState activationState) {
    super.startup(activationState);
    runtime.bind(opcUa.getServer().getServer());
    runtime.start();
  }

  private void checkPermissions() {
    if (!active) {
      return;
    }
    try {
      // OPC UA replaces this snapshot on edits, including a revoke and restore between checks.
      // Reads, events and sampling always use the live defaults. Idle monitored items need
      // a refresh when permission changes have no accompanying value change.
      AccessControlConfig current = opcUa.getAccessControlConfig();
      AccessControlConfig previous = lastAccessControl.get();
      if (current != previous) {
        runtime.resampleZeroIntervalItems();
        lastAccessControl.compareAndSet(previous, current);
      }
    } catch (RuntimeException failure) {
      logger.warn("Unable to refresh MTConnect monitored items after a permission change", failure);
    }
  }

  private synchronized void serverRestarted(IgnitionOpcUaServer server) {
    // Ignition may have taken a snapshot of its listeners just before shutdown.
    if (active && server == opcUa.getServer()) {
      try {
        runtime.bind(server.getServer());
        runtime.start();
      } catch (RuntimeException failure) {
        // Never interrupt notification of other drivers.
        logger.error("Unable to restore the MTConnect namespaces", failure);
      }
    }
  }

  @Override
  public synchronized void shutdown() {
    active = false;
    if (permissionCheck != null) {
      PollingService.cancelTimer(scheduler, permissionCheck);
      permissionCheck = null;
    }
    lastAccessControl.set(null);
    cachedDefaults.set(null);
    opcUa.removeServerRestartListener(listener);
    try {
      runtime.close();
    } finally {
      BundleUtil.get().removeBundle(BUNDLE);
      super.shutdown();
    }
  }

  @Override
  public boolean isFreeModule() {
    return true;
  }
}
