package com.kevinherron.ignition.mtconnect;

import com.inductiveautomation.ignition.gateway.opcua.server.api.Device;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceContext;
import com.inductiveautomation.ignition.gateway.secrets.Secret;
import com.inductiveautomation.ignition.gateway.secrets.SecretException;
import com.kevinherron.mtconnect.core.MtConnectRuntime;
import com.kevinherron.opcua.mtconnect.MtConnectBinding.AgentOptions;
import java.util.Optional;
import org.eclipse.milo.opcua.sdk.server.AddressSpaceComposite;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Ignition manages this device's lifetime. The shared instance namespace serves all UA requests.
 */
final class MtConnectDevice extends AddressSpaceComposite implements Device {
  private static final Logger logger = LoggerFactory.getLogger(MtConnectDevice.class);

  private final MtConnectRuntime runtime;
  private final DeviceContext context;
  private final MtConnectDeviceConfig settings;
  private final AgentOptions options;

  private volatile MtConnectRuntime.Agent agent;
  private volatile String status = "Stopped";

  MtConnectDevice(
      MtConnectRuntime runtime,
      DeviceContext context,
      DevicePermissions permissions,
      MtConnectDeviceConfig settings) {
    super(context.getServer());
    this.runtime = runtime;
    this.context = context;
    this.settings = settings;

    options =
        new AgentOptions(
            Optional.of(context.getRootNodeId()),
            node -> node.getFilterChain().addLast(permissions),
            permissions::allowEvents);
  }

  @Override
  public synchronized void startup() {
    if (agent != null) {
      return;
    }

    try {
      var config = settings.toAgent(context.getName());
      var authorization = authorization();

      // DeviceManager starts the replacement devices before the server restart callback.
      // Binding here retires the old server but defers the readers until the hook calls start().
      runtime.bind(context.getServer());
      agent = runtime.register(config, authorization, options);
    } catch (SecretException e) {
      status = "Error resolving authorization";
      logger.error("Unable to resolve Authorization for MTConnect device {}", context.getName());
    } catch (RuntimeException e) {
      status = "Error";
      logger.error("Unable to start MTConnect device {}", context.getName(), e);
    }
  }

  private Optional<String> authorization() throws SecretException {
    if (settings.authorization() == null) {
      return Optional.empty();
    }
    var secret = Secret.create(context.getGatewayContext(), settings.authorization());
    try (var value = secret.getPlaintext()) {
      return Optional.of(value.getAsString());
    }
  }

  @Override
  public String getStatus() {
    MtConnectRuntime.Agent current = agent;
    if (current == null) {
      return status;
    }
    return switch (current.state()) {
      case CONNECTING -> "Connecting";
      case CONNECTED -> "Connected";
      case DISCONNECTED -> "Disconnected";
      case STOPPED -> "Stopped";
    };
  }

  @Override
  public synchronized void shutdown() {
    status = "Stopped";
    MtConnectRuntime.Agent previous = agent;
    if (previous != null) {
      agent = null;
      previous.close();
    }
  }
}
