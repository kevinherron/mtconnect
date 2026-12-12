package com.kevinherron.mtconnect.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.kevinherron.mtconnect.core.MtConnectRuntime;
import com.kevinherron.opcua.mtconnect.MtConnectBinding.AgentOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.Security;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.IdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.UsernameIdentityValidator;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.BuildInfo;
import org.eclipse.milo.opcua.stack.core.types.structured.UserTokenPolicy;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Command-line entry point for the MTConnect OPC UA server. */
public final class MtConnectServer implements AutoCloseable {
  private static final Logger logger = LoggerFactory.getLogger(MtConnectServer.class);
  private static final String PRODUCT_URI = "https://github.com/kevinherron/mtconnect";
  private static final String NAME = "MTConnect OPC UA Server";

  private final Deque<AutoCloseable> resources = new ArrayDeque<>();

  private MtConnectServer() {}

  public static void main(String[] args) throws Exception {
    if (args.length > 1) {
      throw new IllegalArgumentException("Usage: java -jar mtconnect-server.jar [data-directory]");
    }

    Path directory = Path.of(args.length == 1 ? args[0] : "data").toAbsolutePath();
    MtConnectServer server;
    try {
      server = start(directory, System::getenv);
    } catch (Exception | Error failure) {
      Stack.releaseSharedResources();
      throw failure;
    }
    // The command-line process owns Milo's shared runtime. Release it last, even on close errors.
    server.resources.addLast(Stack::releaseSharedResources);
    var stopped = new CountDownLatch(1);

    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  try {
                    server.close();
                    logger.info("Server stopped");
                  } catch (Exception e) {
                    logger.error("Server shutdown failed", e);
                  } finally {
                    stopped.countDown();
                  }
                },
                "mtconnect-shutdown"));

    stopped.await();
  }

  static MtConnectServer start(Path directory, Function<String, String> environment)
      throws Exception {
    logger.info("Reading server configuration from {}", directory);
    ServerConfiguration config = ServerConfiguration.load(directory);
    var server = new MtConnectServer();
    try {
      server.startup(
          directory,
          config,
          key -> {
            String secret = environment.apply(key);
            if (secret == null || secret.isBlank()) {
              throw new IllegalArgumentException("Missing or blank environment variable " + key);
            }
            return secret;
          });
      return server;
    } catch (Exception | Error failure) {
      try {
        server.close();
      } catch (Exception e) {
        failure.addSuppressed(e);
      }
      throw failure;
    }
  }

  private void startup(Path directory, ServerConfiguration config, Function<String, String> secrets)
      throws Exception {
    if (config.policies().contains(SecurityPolicy.Aes256_Sha256_RsaPss)) {
      Security.addProvider(new BouncyCastleProvider());
    }
    if (config.policies().contains(SecurityPolicy.None)) {
      logger.warn(
          "Unsecured anonymous OPC UA sessions enabled on {}:{}",
          config.bindAddress(),
          config.port());
    }

    var users = createValidator(config, secrets);
    var runtime = new MtConnectRuntime();
    OpcUaServer server;
    try {
      // Validate every credential before creating the application identity or opening a port.
      for (var agent : config.agents()) {
        var authorization = agent.authorizationEnv().map(secrets);
        try {
          runtime.register(agent.config(), authorization, AgentOptions.DEFAULT);
        } catch (IllegalArgumentException e) {
          if (authorization.isPresent()) {
            throw new IllegalArgumentException(
                "Invalid Authorization header in " + agent.authorizationEnv().orElseThrow());
          }
          throw e;
        }
      }

      server = createServer(directory, config, secrets, users);
    } finally {
      // Readers and namespaces must close before the server, even on partial startup.
      resources.push(runtime);
    }

    runtime.bind(server);
    runtime.installConditionRefresh();
    server.startup().get();
    runtime.start();
  }

  private OpcUaServer createServer(
      Path directory,
      ServerConfiguration config,
      Function<String, String> secrets,
      IdentityValidator users)
      throws Exception {
    Path security = Files.createDirectories(directory.resolve("security"));
    var store = own(ServerIdentity.newStore(security, config.keyStorePasswordEnv().map(secrets)));
    // Initialize after registration so partial WatchService setup is closed on failure.
    var trust = own(ServerIdentity.newTrustList(security.resolve("pki")));
    trust.initialize();
    var identity = ServerIdentity.load(security, store, trust, config.hostnames());

    var serverConfig =
        OpcUaServerConfig.builder()
            .setApplicationName(LocalizedText.english(NAME))
            .setApplicationUri(identity.applicationUri())
            .setProductUri(PRODUCT_URI)
            .setBuildInfo(
                new BuildInfo(
                    PRODUCT_URI,
                    "MTConnect",
                    NAME,
                    MtConnectServer.class.getPackage().getImplementationVersion(),
                    "",
                    DateTime.MIN_VALUE))
            .setCertificateManager(identity.manager())
            .setIdentityValidator(users)
            .setEndpoints(endpoints(config, identity))
            .build();

    var server =
        new OpcUaServer(
            serverConfig,
            profile -> new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()));
    resources.push(() -> server.shutdown().get());
    return server;
  }

  private static IdentityValidator createValidator(
      ServerConfiguration config, Function<String, String> secrets) {
    if (config.users().isEmpty()) {
      return AnonymousIdentityValidator.INSTANCE;
    }

    Map<String, byte[]> passwords = new HashMap<>();
    config
        .users()
        .forEach((name, variable) -> passwords.put(name, secrets.apply(variable).getBytes(UTF_8)));
    return new UsernameIdentityValidator(
        challenge -> {
          byte[] expected = passwords.get(challenge.getUsername());
          return expected != null
              && MessageDigest.isEqual(expected, challenge.getPassword().getBytes(UTF_8));
        });
  }

  private static Set<EndpointConfig> endpoints(
      ServerConfiguration config, ServerIdentity identity) {
    Set<EndpointConfig> endpoints = new LinkedHashSet<>();
    for (String hostname : config.hostnames()) {
      var base =
          EndpointConfig.newBuilder()
              .setBindAddress(config.bindAddress())
              .setBindPort(config.port())
              .setHostname(hostname)
              .setPath(config.path())
              .setCertificate(identity.certificate());

      for (SecurityPolicy policy : config.policies()) {
        var mode =
            policy == SecurityPolicy.None
                ? MessageSecurityMode.None
                : MessageSecurityMode.SignAndEncrypt;
        var token =
            config.users().isEmpty()
                ? OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS
                : new UserTokenPolicy(
                    "username", UserTokenType.UserName, null, null, policy.getUri());
        endpoints.add(
            base.copy()
                .setSecurityPolicy(policy)
                .setSecurityMode(mode)
                .addTokenPolicy(token)
                .build());
      }

      // Milo only installs discovery services on paths ending with /discovery.
      endpoints.add(base.copy().setPath(config.path() + "/discovery").build());
    }
    return endpoints;
  }

  private <T extends AutoCloseable> T own(T resource) {
    resources.push(resource);
    return resource;
  }

  /** Close resources in reverse startup order, including after partial startup failure. */
  @Override
  public synchronized void close() throws Exception {
    Exception failure = null;
    while (!resources.isEmpty()) {
      try {
        resources.pop().close();
      } catch (Exception e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }
}
