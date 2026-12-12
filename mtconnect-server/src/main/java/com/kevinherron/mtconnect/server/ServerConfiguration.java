package com.kevinherron.mtconnect.server;

import com.kevinherron.mtconnect.core.AgentConfiguration;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigParseOptions;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;

/** Immutable configuration. Secret references are environment variable names, never credentials. */
record ServerConfiguration(
    String bindAddress,
    int port,
    List<String> hostnames,
    String path,
    List<SecurityPolicy> policies,
    Map<String, String> users,
    Optional<String> keyStorePasswordEnv,
    List<Agent> agents) {

  private static final String DEFAULTS = "default-server.conf";
  private static final Set<SecurityPolicy> SUPPORTED_POLICIES =
      Set.of(
          SecurityPolicy.None,
          SecurityPolicy.Basic256Sha256,
          SecurityPolicy.Aes128_Sha256_RsaOaep,
          SecurityPolicy.Aes256_Sha256_RsaPss);

  static ServerConfiguration load(Path directory) throws IOException {
    Files.createDirectories(directory);
    Path file = directory.resolve("server.conf");

    if (Files.notExists(file)) {
      try (var input = ServerConfiguration.class.getResourceAsStream("/" + DEFAULTS)) {
        if (input == null) {
          throw new IOException("Missing " + DEFAULTS);
        }
        Files.copy(input, file);
      }
    }

    var required = ConfigParseOptions.defaults().setAllowMissing(false);
    return parse(ConfigFactory.parseFile(file.toFile(), required));
  }

  static ServerConfiguration parse(Config overrides) {
    Config config = overrides.withFallback(ConfigFactory.parseResources(DEFAULTS)).resolve();
    checkKeys(
        config,
        "bind-address",
        "bind-port",
        "endpoint-hostnames",
        "endpoint-path",
        "security-policies",
        "users",
        "keystore-password-env",
        "agents");

    int port = config.getInt("bind-port");
    if (port < 1 || port > 65535 || port != config.getDouble("bind-port")) {
      throw new IllegalArgumentException("bind-port must be an integer between 1 and 65535");
    }

    String path = config.getString("endpoint-path");
    if (!path.matches("(/[A-Za-z0-9._~-]+)*") || path.endsWith("/discovery")) {
      throw new IllegalArgumentException("Invalid endpoint-path or reserved /discovery suffix");
    }

    List<String> hostnames =
        config.getStringList("endpoint-hostnames").stream().distinct().toList();
    if (hostnames.isEmpty()) {
      throw new IllegalArgumentException("At least one endpoint-hostname is required");
    }
    for (String hostname : hostnames) {
      if (!hostname.equals(URI.create("opc.tcp://" + hostname).getHost())) {
        throw new IllegalArgumentException("Invalid endpoint hostname " + hostname);
      }
    }

    var policies =
        config.getEnumList(SecurityPolicy.class, "security-policies").stream().distinct().toList();
    if (policies.isEmpty() || !SUPPORTED_POLICIES.containsAll(policies)) {
      throw new IllegalArgumentException("Choose security-policies from " + SUPPORTED_POLICIES);
    }

    Map<String, String> users = new HashMap<>();
    for (Config user : config.getConfigList("users")) {
      checkKeys(user, "name", "password-env");
      String name = nonBlank(user, "name");
      if (users.put(name, nonBlank(user, "password-env")) != null) {
        throw new IllegalArgumentException("Duplicate user " + name);
      }
    }
    if (!users.isEmpty() && policies.contains(SecurityPolicy.None)) {
      throw new IllegalArgumentException("Remove the None security policy when configuring users");
    }

    var agents = config.getConfigList("agents").stream().map(Agent::parse).toList();
    if (agents.isEmpty()
        || agents.stream().map(agent -> agent.config().id()).distinct().count() != agents.size()) {
      throw new IllegalArgumentException("Configure one or more agents with unique ids");
    }

    return new ServerConfiguration(
        nonBlank(config, "bind-address"),
        port,
        hostnames,
        path,
        policies,
        Map.copyOf(users),
        optionalString(config, "keystore-password-env"),
        agents);
  }

  private static void checkKeys(Config config, String... allowed) {
    Set<String> keys = Set.of(allowed);
    for (String key : config.root().keySet()) {
      if (!keys.contains(key)) {
        throw new IllegalArgumentException("Unknown configuration key " + key);
      }
    }
  }

  private static String nonBlank(Config config, String key) {
    String value = config.getString(key);
    if (value.isBlank()) {
      throw new IllegalArgumentException(key + " must have a value");
    }
    return value;
  }

  private static Optional<String> optionalString(Config config, String key) {
    return config.hasPath(key) ? Optional.of(nonBlank(config, key)) : Optional.empty();
  }

  record Agent(AgentConfiguration config, Optional<String> authorizationEnv) {
    private static Agent parse(Config config) {
      checkKeys(
          config, "id", "url", "interval", "timeout", "max-document-bytes", "authorization-env");

      String id = nonBlank(config, "id");
      if (!id.matches("[A-Za-z0-9._-]+")) {
        throw new IllegalArgumentException(
            "Agent ids must use letters, digits, dots, underscores or hyphens");
      }

      long limit =
          config.hasPath("max-document-bytes")
              ? config.getBytes("max-document-bytes")
              : AgentConfiguration.DEFAULT_MAX_DOCUMENT_BYTES;
      if (limit < 1 || limit > Integer.MAX_VALUE) {
        throw new IllegalArgumentException("max-document-bytes must be between 1 and 2147483647");
      }

      var auth = optionalString(config, "authorization-env");
      var agent =
          new AgentConfiguration(
              id,
              AgentConfiguration.parseUrl(config.getString("url"), auth.isPresent()),
              config.hasPath("interval")
                  ? config.getDuration("interval")
                  : AgentConfiguration.DEFAULT_INTERVAL,
              config.hasPath("timeout")
                  ? config.getDuration("timeout")
                  : AgentConfiguration.DEFAULT_TIMEOUT,
              (int) limit);
      return new Agent(agent, auth);
    }
  }
}
