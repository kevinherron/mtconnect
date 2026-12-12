package com.kevinherron.mtconnect.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.typesafe.config.ConfigFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ServerConfigurationTest {

  @Test
  void containerRequiresEncryptedSessionsAndUsesTheSuppliedAddresses() {
    var environment =
        ConfigFactory.parseMap(
            Map.of(
                "MTCONNECT_HOSTNAME", "ua.example.com",
                "MTCONNECT_AGENT_URL", "https://mill.example.com/agent/"));
    var file = ConfigFactory.parseFile(Path.of("docker/server.conf").toFile());
    var config = ServerConfiguration.parse(file.resolveWith(environment));

    assertEquals("0.0.0.0", config.bindAddress());
    assertEquals(List.of("ua.example.com"), config.hostnames());
    assertEquals(List.of(SecurityPolicy.Basic256Sha256), config.policies());
    assertEquals(
        "https://mill.example.com/agent/", config.agents().get(0).config().url().toString());
  }

  @Test
  void containerDemoUsesTheComposeAgent() {
    var file = ConfigFactory.parseFile(Path.of("../interop/server-docker.conf").toFile());
    var config = ServerConfiguration.parse(file);

    assertEquals("0.0.0.0", config.bindAddress());
    assertEquals(List.of(SecurityPolicy.None), config.policies());
    var agent = config.agents().get(0).config();
    assertEquals("cpp", agent.id());
    assertEquals("http://cpp:5000/", agent.url().toString());
  }

  @Test
  void writesDefaultsOnceAndPreservesLocalOverrides(@TempDir Path directory) throws Exception {
    var defaults = ServerConfiguration.load(directory);
    assertEquals("127.0.0.1", defaults.bindAddress());
    Path file = directory.resolve("server.conf");
    assertTrue(Files.isRegularFile(file));

    String overrides =
        """
bind-port = 4848
agents = [
  {id = mill, url = "https://cnc.example.com/agent", authorization-env = MILL_AUTH, interval = 250ms},
  {id = lathe, url = "http://192.0.2.1:5000/", max-document-bytes = 64MiB}
]
""";
    Files.writeString(file, overrides);
    var config = ServerConfiguration.load(directory);
    assertEquals(overrides, Files.readString(file));
    assertEquals(4848, config.port());
    assertEquals(defaults.path(), config.path());
    assertEquals(2, config.agents().size());
    assertEquals(Duration.ofMillis(250), config.agents().get(0).config().interval());
    assertEquals("MILL_AUTH", config.agents().get(0).authorizationEnv().orElseThrow());
    assertEquals(Duration.ofSeconds(15), config.agents().get(1).config().timeout());
    assertEquals(64 * 1024 * 1024, config.agents().get(1).config().maxDocumentBytes());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "bind-port=65536",
        "bind-port=4840.5",
        "endpoint-hostnames=[\"localhost:4840\"]",
        "endpoint-path=\"/factory/discovery\"",
        "security-policies=[Basic128Rsa15]",
        "security-policy=[Basic256Sha256]",
        "users=[{name=reader,password-env=PASSWORD}]",
        "agents=[]",
        "agents=[{id=a,url=\"http://mill\"},{id=a,url=\"http://lathe\"}]",
        "agents=[{id=a,url=\"http://mill\",authorization-env=SECRET}]",
        "agents=[{id=a,url=\"http://u:p@mill\"}]",
        "agents=[{id=a,url=\"http://mill\",max-document-bytes=0}]",
        "agents=[{id=a,url=\"//mill\"}]",
        "agents=[{id=a,url=\"http://mill\",interval=0ms}]"
      })
  void rejectsUnsafeOrAmbiguousConfiguration(String input) {
    assertThrows(
        IllegalArgumentException.class,
        () -> ServerConfiguration.parse(ConfigFactory.parseString(input)));
  }

  @Test
  void missingUserSecretFailsBeforeCreatingKeysOrOpeningEndpoints(@TempDir Path directory)
      throws Exception {
    Files.writeString(
        directory.resolve("server.conf"),
        """
        security-policies = [Basic256Sha256]
        users = [{ name = reader, password-env = PASSWORD }]
        """);

    var failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> MtConnectServer.start(directory, key -> null).close());
    assertTrue(failure.getMessage().contains("PASSWORD"));
    assertFalse(Files.exists(directory.resolve("security")));
  }

  @Test
  void protectsMalformedAgentCredentialsInDiagnostics(@TempDir Path directory) throws Exception {
    Files.writeString(
        directory.resolve("server.conf"),
        """
        agents = [{ id = mill, url = "https://mill.example/", authorization-env = MILL_AUTH }]
        """);

    var failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> MtConnectServer.start(directory, key -> "Bearer confidential\n").close());
    assertTrue(failure.getMessage().contains("MILL_AUTH"));
    assertFalse(failure.getMessage().contains("confidential"));
    assertNull(failure.getCause());
    assertFalse(Files.exists(directory.resolve("security")));
  }
}
