package com.kevinherron.mtconnect.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Map;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.DefaultClientCertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.MemoryCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.MemoryTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.validation.ValidationCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class ServerSecurityIT {
  private static final String CLIENT_URI = "urn:mtconnect:test:client";

  @Test
  void refusesToGenerateANewIdentityOverAnExistingKeyStore(@TempDir Path directory)
      throws Exception {
    Files.writeString(directory.resolve("server.conf"), "keystore-password-env = SERVER_PASSWORD");
    var security = Files.createDirectory(directory.resolve("security"));
    var file = security.resolve("certificates.pfx");

    KeyStore store = KeyStore.getInstance("PKCS12");
    store.load(null, null);
    try (var output = Files.newOutputStream(file)) {
      store.store(output, "secret".toCharArray());
    }

    byte[] original = Files.readAllBytes(file);
    var failure =
        assertThrows(
            IOException.class, () -> MtConnectServer.start(directory, key -> "secret").close());
    assertTrue(failure.getMessage().contains("server-rsa-sha256"));
    assertArrayEquals(original, Files.readAllBytes(file));
    assertFalse(Files.exists(security.resolve("server.der")));
    assertFalse(Files.exists(security.resolve("keystore.password")));
  }

  @Test
  @Timeout(60)
  void rejectsUntrustedClientsAndRequiresCredentialsAfterTrust(@TempDir Path directory)
      throws Exception {
    int port;
    try (var socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    String url = "opc.tcp://127.0.0.1:" + port + "/factory/discovery";
    Files.writeString(
        directory.resolve("server.conf"),
        """
        bind-port = %d
        endpoint-hostnames = ["127.0.0.1"]
        endpoint-path = "/factory"
        security-policies = [Basic256Sha256, Aes128_Sha256_RsaOaep, Aes256_Sha256_RsaPss]
        users = [{name = reader, password-env = PASSWORD}]
        agents = [{id = offline, url = "http://127.0.0.1:1/"}]
        """
            .formatted(port));

    Map<String, String> environment = Map.of("PASSWORD", "correct credential");
    KeyPair keys = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
    var certificate =
        new SelfSignedCertificateBuilder(keys)
            .setApplicationUri(CLIENT_URI)
            .setCommonName("MTConnect test client")
            .addIpAddress("127.0.0.1")
            .build();

    Path security = directory.resolve("security");
    byte[] serverCertificate;
    var trust = new MemoryTrustListManager();

    try (var ignoredServer = MtConnectServer.start(directory, environment::get)) {
      serverCertificate = Files.readAllBytes(security.resolve("server.der"));
      trust.addTrustedCertificate(CertificateUtil.decodeCertificate(serverCertificate));
      var client =
          client(
              url, trust, keys, certificate, SecurityPolicy.Basic256Sha256, "correct credential");
      try {
        assertThrows(UaException.class, client::connect);
      } finally {
        client.disconnect();
      }

      try (var rejected = Files.list(security.resolve("rejected"))) {
        Path entry = rejected.findFirst().orElseThrow();
        assertArrayEquals(certificate.getEncoded(), Files.readAllBytes(entry));
        Files.move(entry, security.resolve("pki/trusted/certs/client.der"));
      }
    }

    // Reuse the same application identity and port after the process restarts.
    try (var ignoredServer = MtConnectServer.start(directory, environment::get)) {
      assertArrayEquals(serverCertificate, Files.readAllBytes(security.resolve("server.der")));

      var invalid =
          client(url, trust, keys, certificate, SecurityPolicy.Basic256Sha256, "incorrect");
      try {
        assertThrows(UaException.class, invalid::connect);
      } finally {
        invalid.disconnect();
      }

      for (SecurityPolicy policy :
          new SecurityPolicy[] {
            SecurityPolicy.Basic256Sha256,
            SecurityPolicy.Aes128_Sha256_RsaOaep,
            SecurityPolicy.Aes256_Sha256_RsaPss
          }) {
        var client = client(url, trust, keys, certificate, policy, "correct credential");
        try {
          client.connect();
          var value =
              client.readValue(0, TimestampsToReturn.Both, NodeIds.Server_ServerStatus_State);
          assertTrue(value.getStatusCode().isGood(), value.toString());
        } finally {
          client.disconnect();
        }
      }
    }

    Path keyStore = security.resolve("certificates.pfx");
    Files.move(keyStore, security.resolve("backup.pfx"));
    var failure =
        assertThrows(
            IOException.class, () -> MtConnectServer.start(directory, environment::get).close());
    assertTrue(failure.getMessage().contains("certificates.pfx"));
    assertFalse(Files.exists(keyStore));
    assertArrayEquals(serverCertificate, Files.readAllBytes(security.resolve("server.der")));
  }

  private static OpcUaClient client(
      String url,
      MemoryTrustListManager trust,
      KeyPair keys,
      X509Certificate certificate,
      SecurityPolicy policy,
      String password)
      throws UaException {
    var validator =
        new DefaultClientCertificateValidator(
            trust, ValidationCheck.ALL_OPTIONAL_CHECKS, new MemoryCertificateQuarantine());
    return OpcUaClient.create(
        url,
        endpoints -> {
          for (var endpoint : endpoints) {
            assertEquals(MessageSecurityMode.SignAndEncrypt, endpoint.getSecurityMode());
            var uri = endpoint.getSecurityPolicyUri();
            assertNotNull(uri);
            var tokens = endpoint.getUserIdentityTokens();
            assertNotNull(tokens);
            assertTrue(tokens.length > 0, "Missing user identity tokens");
            for (var token : tokens) {
              assertEquals(UserTokenType.UserName, token.getTokenType());
              assertEquals(uri, token.getSecurityPolicyUri());
            }
          }
          return endpoints.stream()
              .filter(e -> policy.getUri().equals(e.getSecurityPolicyUri()))
              .findFirst();
        },
        transport -> {},
        builder ->
            builder
                .setApplicationUri(CLIENT_URI)
                .setCertificate(certificate)
                .setCertificateChain(new X509Certificate[] {certificate})
                .setKeyPair(keys)
                .setCertificateValidator(validator)
                .setIdentityProvider(new UsernameProvider("reader", password)));
  }
}
