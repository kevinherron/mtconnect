package com.kevinherron.ignition.mtconnect;

import static org.testcontainers.utility.MountableFile.forClasspathResource;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.mussonindustrial.testcontainers.ignition.IgnitionContainer;
import com.mussonindustrial.testcontainers.ignition.IgnitionGatewayEdition;
import com.mussonindustrial.testcontainers.ignition.IgnitionModule;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.MountableFile;

/** Initial commissioning only. Subsequent changes go through the Gateway's resource API. */
final class Provisioning {
  private static final String EXTERNAL = "/usr/local/bin/ignition/data/config/resources/external/";
  static final String VERSION = System.getProperty("ignition.image.version");

  static final Path MODULE = Path.of(System.getProperty("mtconnect.module.path")).normalize();

  static IgnitionContainer container(
      String network, Path trustStore, Gateway.Installation installation) throws Exception {
    if (!Files.isRegularFile(MODULE)) {
      throw new IllegalStateException(
          "Missing " + MODULE + ". Build :mtconnect-ignition-build with -am.");
    }
    var container =
        new IgnitionContainer("inductiveautomation/ignition:" + VERSION)
            .acceptLicense()
            .withCredentials("admin", UUID.randomUUID().toString())
            .withGatewayName("MTConnect-IT")
            .withEdition(IgnitionGatewayEdition.STANDARD)
            .withQuickStart(false)
            .withAllowUnsignedModules()
            .withModules(IgnitionModule.OPC_UA)
            .withNetworkMode(network)
            .withCreateContainerCmdModifier(
                cmd ->
                    cmd.getHostConfig()
                        .withPublishAllPorts(false)
                        .withPortBindings(
                            loopback(8088), loopback(8043), loopback(8060), loopback(62541)));

    if (installation != Gateway.Installation.UPLOAD) {
      container.withThirdPartyModule(MODULE);
      if (installation == Gateway.Installation.PRELOAD_WITH_HOST_ACCESS) {
        container.withAccessToHost(true);
      }
    } else {
      // Match testcontainers-ignition's module-specific trust for an archive uploaded later.
      container.withEnv("GATEWAY_MODULES_ENABLED", Gateway.OPC + "," + Gateway.DRIVER);
      container.withEnv("ACCEPT_MODULE_CERTS", Gateway.DRIVER);
      container.withEnv("ACCEPT_MODULE_LICENSES", Gateway.DRIVER);
    }
    if (trustStore != null) {
      container
          .withCopyFileToContainer(MountableFile.forHostPath(trustStore, 0444), "/mill.p12")
          .withAdditionalArgs(
              "-Djavax.net.ssl.trustStore=/mill.p12",
              "-Djavax.net.ssl.trustStorePassword=temporary");
    }

    // Commissioning otherwise replaces the permission assignments with Administrator only.
    resource(container, "ignition/security-properties", false);
    resource(container, "ignition/security-levels", true);
    resource(container, "com.inductiveautomation.opcua/server-config", true);
    return container;
  }

  private static PortBinding loopback(int port) {
    return new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(port));
  }

  private static void resource(IgnitionContainer container, String type, boolean overridable) {
    String name = type.substring(type.indexOf('/') + 1);
    container.withCopyFileToContainer(
        forClasspathResource("gateway/" + name + ".json"), EXTERNAL + type + "/config.json");
    descriptor(container, type, overridable);
  }

  private static void descriptor(IgnitionContainer container, String type, boolean overridable) {
    var descriptor =
        """
        {"scope":"A","version":1,"restricted":false,"overridable":%s,
         "files":["config.json"],"attributes":{}}
        """
            .formatted(overridable);
    container.withCopyToContainer(Transferable.of(descriptor), EXTERNAL + type + "/resource.json");
  }

  /** A different test key for each Gateway. Only its digest goes into the configuration. */
  static String apiKey(IgnitionContainer container) throws Exception {
    var bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    var base64 = Base64.getUrlEncoder().withoutPadding();
    var digest = MessageDigest.getInstance("SHA-256").digest(bytes);
    var config =
        """
        {
          "profile": {
            "type": "basic-token",
            "secureChannelRequired": false,
            "timestamp": %d,
            "securityLevels": [
              {"name": "Authenticated", "children": []},
              {"name": "GatewayTests", "children": []}
            ]
          },
          "settings": {"tokenHash": "%s"}
        }
        """
            .formatted(System.currentTimeMillis(), base64.encodeToString(digest));
    String type = "ignition/api-token/suite";
    container.withCopyToContainer(Transferable.of(config), EXTERNAL + type + "/config.json");
    descriptor(container, type, true);
    return "suite:" + base64.encodeToString(bytes);
  }
}
