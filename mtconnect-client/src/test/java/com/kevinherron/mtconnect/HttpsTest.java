package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.Fixtures.PROBE;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.BasicAuthenticator;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class HttpsTest {
  @Test
  @Timeout(20)
  void injectedTrustAndChallengeCredentials(@TempDir Path directory) throws Exception {
    KeyStore identity = generateCertificate(directory.resolve("agent.p12"));
    var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(identity, "temporary".toCharArray());
    var serverTls = SSLContext.getInstance("TLS");
    serverTls.init(keys.getKeyManagers(), null, null);

    var server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(serverTls));
    server
        .createContext(
            "/probe",
            exchange -> {
              try (exchange) {
                TestAgent.send(exchange, 200, PROBE);
              }
            })
        .setAuthenticator(
            new BasicAuthenticator("agent") {
              @Override
              public boolean checkCredentials(String user, String password) {
                return user.equals("reader") && password.equals("test-pass");
              }
            });
    server.start();

    try {
      URI address = URI.create("https://127.0.0.1:" + server.getAddress().getPort());
      try (var client = MtConnectClient.builder(address).build()) {
        assertThrows(SSLHandshakeException.class, client::probe);
      }

      KeyStore trust = KeyStore.getInstance("PKCS12");
      trust.load(null, null);
      trust.setCertificateEntry("agent", identity.getCertificate("agent"));
      var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      managers.init(trust);
      var clientTls = SSLContext.getInstance("TLS");
      clientTls.init(null, managers.getTrustManagers(), null);

      HttpClient http =
          HttpClient.newBuilder()
              .sslContext(clientTls)
              .authenticator(
                  new Authenticator() {
                    @Override
                    protected PasswordAuthentication getPasswordAuthentication() {
                      return new PasswordAuthentication("reader", "test-pass".toCharArray());
                    }
                  })
              .build();
      try (var client = MtConnectClient.builder(address).httpClient(http).build()) {
        assertEquals("Mill", client.probe().devices().get(0).name());
      }
    } finally {
      server.stop(0);
    }
  }

  // Create a short-lived loopback identity with the same JDK as the test. Avoid a checked-in key.
  private static KeyStore generateCertificate(Path file) throws Exception {
    var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
    var process =
        new ProcessBuilder(
                keytool.toString(),
                "-genkeypair",
                "-alias",
                "agent",
                "-keyalg",
                "EC",
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=ip:127.0.0.1",
                "-validity",
                "1",
                "-keystore",
                file.toString(),
                "-storetype",
                "PKCS12",
                "-storepass",
                "temporary")
            .redirectErrorStream(true)
            .start();
    try {
      assertTrue(process.waitFor(10, TimeUnit.SECONDS));
      assertEquals(
          0,
          process.exitValue(),
          new String(
              process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
      return KeyStore.getInstance(file.toFile(), "temporary".toCharArray());
    } finally {
      process.destroyForcibly();
    }
  }
}
