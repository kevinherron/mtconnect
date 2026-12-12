package com.kevinherron.ignition.mtconnect;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;

/** One short-lived certificate for the fixture. Only its public certificate goes to Ignition. */
final class MillIdentity implements AutoCloseable {
  private final Path dir = Files.createTempDirectory(Path.of("target"), "mill-");
  private final Path identity = dir.resolve("identity.p12");
  final Path trust = dir.resolve("trust.p12");
  final Path cert = dir.resolve("mill.crt");
  final Path key = dir.resolve("mill.key");

  MillIdentity() throws IOException {}

  void generate() throws Exception {
    Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
    var process =
        new ProcessBuilder(
                keytool.toString(),
                "-genkeypair",
                "-alias",
                "mill",
                "-keyalg",
                "EC",
                "-dname",
                "CN=mill",
                "-ext",
                "SAN=dns:mill",
                "-validity",
                "1",
                "-keystore",
                identity.toString(),
                "-storetype",
                "PKCS12",
                "-storepass",
                "temporary")
            .redirectErrorStream(true)
            .start();
    try {
      assertTrue(process.waitFor(15, SECONDS), "keytool timeout");
      assertEquals(
          0, process.exitValue(), new String(process.getInputStream().readAllBytes(), UTF_8));
    } finally {
      process.destroyForcibly();
    }

    var password = "temporary".toCharArray();
    var store = KeyStore.getInstance(identity.toFile(), password);
    var certificate = store.getCertificate("mill");
    writePem(cert, "CERTIFICATE", certificate.getEncoded());
    writePem(key, "PRIVATE KEY", store.getKey("mill", password).getEncoded());
    var anchors = KeyStore.getInstance("PKCS12");
    anchors.load(null, null);
    anchors.setCertificateEntry("mill", certificate);
    try (var out = Files.newOutputStream(trust)) {
      anchors.store(out, password);
    }
  }

  private static void writePem(Path path, String type, byte[] bytes) throws IOException {
    Files.writeString(
        path,
        "-----BEGIN "
            + type
            + "-----\n"
            + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(bytes)
            + "\n-----END "
            + type
            + "-----\n");
  }

  @Override
  public void close() throws IOException {
    Files.deleteIfExists(identity);
    Files.deleteIfExists(key);
    Files.deleteIfExists(cert);
    Files.deleteIfExists(trust);
    Files.delete(dir);
  }
}
