package com.kevinherron.ignition.mtconnect;

import com.codahale.metrics.health.HealthCheck;
import com.inductiveautomation.ignition.gateway.config.ValidationErrors;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.SchemaUtil;
import com.inductiveautomation.ignition.gateway.opcua.server.api.Device;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceContext;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceExtensionPoint;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceProfileConfig;
import com.inductiveautomation.ignition.gateway.opcua.server.api.RolePermissionMapping;
import com.inductiveautomation.ignition.gateway.secrets.SecretReferenceProperty;
import com.inductiveautomation.ignition.gateway.web.nav.ExtensionPointResourceForm;
import com.inductiveautomation.ignition.gateway.web.nav.WebUiComponent;
import com.kevinherron.mtconnect.core.MtConnectRuntime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

final class MtConnectDeviceExtensionPoint extends DeviceExtensionPoint<MtConnectDeviceConfig> {
  static final String TYPE_ID = "com.kevinherron.mtconnect-driver";

  private final MtConnectRuntime runtime;
  private final Supplier<List<RolePermissionMapping>> defaultPermissions;

  MtConnectDeviceExtensionPoint(
      MtConnectRuntime runtime, Supplier<List<RolePermissionMapping>> defaultPermissions) {
    super(
        TYPE_ID,
        "MtConnect.Device.Name",
        "MtConnect.Device.Description",
        MtConnectDeviceConfig.class);
    this.runtime = runtime;
    this.defaultPermissions = defaultPermissions;

    addReferenceProperty(
        "authorization",
        SecretReferenceProperty.<MtConnectDeviceConfig>builder()
            .setGetSecretConfigFunction(MtConnectDeviceConfig::authorization)
            .setUpdateSecretConfigFunction(MtConnectDeviceConfig::withAuthorization)
            .build());
  }

  @Override
  public Optional<MtConnectDeviceConfig> defaultSettings() {
    return Optional.of(MtConnectDeviceConfig.DEFAULT);
  }

  @Override
  protected void validate(MtConnectDeviceConfig settings, ValidationErrors.Builder errors) {
    if (settings == null) {
      errors.addMessage("Agent settings are required");
      return;
    }

    errors.checkField(settings.interval() > 0, "interval", "Enter a positive poll interval");
    errors.checkField(settings.timeout() > 0, "timeout", "Enter a positive timeout");
    errors.checkField(
        settings.maxDocumentBytes() > 0, "maxDocumentBytes", "Enter a positive document size");
    try {
      settings.endpoint();
    } catch (IllegalArgumentException e) {
      errors.addFieldMessage("url", e.getMessage());
    }
  }

  @Override
  public Optional<WebUiComponent> getWebUiComponent(ComponentType type) {
    return Optional.of(
        new ExtensionPointResourceForm(
            DEVICE_RESOURCE_TYPE,
            "Device Connection",
            TYPE_ID,
            SchemaUtil.fromType(DeviceProfileConfig.class),
            SchemaUtil.fromType(MtConnectDeviceConfig.class)));
  }

  @Override
  protected Device createDevice(
      DeviceContext context, DeviceProfileConfig profile, MtConnectDeviceConfig settings) {
    var permissions = new DevicePermissions(profile.rolePermissionMappings(), defaultPermissions);
    return new MtConnectDevice(runtime, context, permissions, settings);
  }

  @Override
  public HealthCheck.Result healthCheck(Device device, String deviceName) {
    String status = device.getStatus();
    return "Connected".equals(status)
        ? HealthCheck.Result.healthy(status)
        : HealthCheck.Result.unhealthy(status);
  }
}
