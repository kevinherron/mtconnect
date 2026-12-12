package com.kevinherron.mtconnect.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.security.DefaultApplicationGroup;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.DefaultServerCertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.FileBasedTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.KeyStoreCertificateStore;
import org.eclipse.milo.opcua.stack.core.security.RsaSha256CertificateFactory;
import org.eclipse.milo.opcua.stack.core.security.TrustListManager;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.validation.CertificateValidationUtil;
import org.eclipse.milo.opcua.stack.core.util.validation.ValidationCheck;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Persistent application identity and the trust policy for incoming client certificates. */
record ServerIdentity(
    CertificateManager manager, X509Certificate certificate, String applicationUri) {
  private static final Logger logger = LoggerFactory.getLogger(ServerIdentity.class);
  private static final String KEY_STORE = "certificates.pfx";

  static FileBasedTrustListManager newTrustList(Path directory) throws IOException {
    return new FileBasedTrustListManager(
        Files.createDirectories(directory.resolve("issuer/certs")),
        Files.createDirectories(directory.resolve("issuer/crl")),
        Files.createDirectories(directory.resolve("trusted/certs")),
        Files.createDirectories(directory.resolve("trusted/crl")));
  }

  static KeyStoreCertificateStore newStore(Path directory, Optional<String> password)
      throws IOException {
    Path keyStore = directory.resolve(KEY_STORE);
    if (Files.notExists(keyStore) && Files.exists(directory.resolve("server.der"))) {
      throw new IOException("Missing " + keyStore + " for existing server identity");
    }
    String secret = password.isPresent() ? password.get() : localPassword(directory, keyStore);

    var settings =
        new KeyStoreCertificateStore.Settings(
            keyStore, secret::toCharArray, alias -> secret.toCharArray());
    return new KeyStoreCertificateStore(settings);
  }

  private static String localPassword(Path directory, Path keyStore) throws IOException {
    Path file = directory.resolve("keystore.password");
    if (Files.notExists(file) && Files.notExists(keyStore)) {
      byte[] random = new byte[32];
      new SecureRandom().nextBytes(random);

      // The temporary file has owner-only permissions on POSIX filesystems.
      Path temporary = Files.createTempFile(directory, ".password", ".tmp");
      try {
        Files.writeString(temporary, Base64.getEncoder().encodeToString(random));
        Files.move(temporary, file);
      } finally {
        Files.deleteIfExists(temporary);
      }
    }
    String password = Files.readString(file).strip();
    if (password.isEmpty()) {
      throw new IOException("Empty keystore password in " + file);
    }
    return password;
  }

  static ServerIdentity load(
      Path directory,
      KeyStoreCertificateStore store,
      TrustListManager trust,
      List<String> hostnames)
      throws Exception {

    // DefaultApplicationGroup generates a certificate if its alias is absent. A misnamed
    // replacement key must not cause the server to silently acquire a different identity.
    boolean existing = Files.exists(directory.resolve(KEY_STORE));
    store.initialize();
    if (existing && !store.contains(NodeIds.RsaSha256ApplicationCertificateType)) {
      throw new IOException("Missing private key alias server-rsa-sha256 in " + KEY_STORE);
    }

    Path rejected = Files.createDirectories(directory.resolve("rejected"));
    var quarantine = new FileBasedCertificateQuarantine(rejected.toFile());
    var validator =
        new DefaultServerCertificateValidator(
            trust, ValidationCheck.ALL_OPTIONAL_CHECKS, quarantine);
    var group =
        DefaultApplicationGroup.createAndInitialize(
            trust, store, new CertificateFactory(hostnames), validator);

    X509Certificate certificate =
        group.getCertificateChain(NodeIds.RsaSha256ApplicationCertificateType)
            .orElseThrow(() -> new IOException("Missing RSA application certificate"))[0];
    certificate.checkValidity();

    KeyPair keys =
        group
            .getKeyPair(NodeIds.RsaSha256ApplicationCertificateType)
            .orElseThrow(() -> new IOException("Missing RSA application private key"));
    if (!(keys.getPublic() instanceof RSAPublicKey publicKey)
        || !(keys.getPrivate() instanceof RSAPrivateKey privateKey)
        || !publicKey.getModulus().equals(privateKey.getModulus())
        || publicKey.getModulus().bitLength() < 2048
        || publicKey.getModulus().bitLength() > 4096) {
      throw new IOException("Expected a matching 2048–4096 bit RSA key and certificate");
    }

    String uri =
        CertificateUtil.getSanUri(certificate)
            .orElseThrow(
                () ->
                    new IOException("Application certificate has no URI subject alternative name"));

    for (String hostname : hostnames) {
      try {
        CertificateValidationUtil.checkHostnameOrIpAddress(certificate, hostname);
      } catch (UaException e) {
        logger.warn(
            "Application certificate does not cover {}. Replace it before connecting securely.",
            hostname);
      }
    }

    byte[] encoded = certificate.getEncoded();
    Path der = directory.resolve("server.der");
    if (!Files.exists(der) || !Arrays.equals(Files.readAllBytes(der), encoded)) {
      Files.write(der, encoded);
    }
    byte[] fingerprint = MessageDigest.getInstance("SHA-256").digest(encoded);
    logger.info(
        "Application {} certificate SHA-256 {}", uri, HexFormat.of().formatHex(fingerprint));

    return new ServerIdentity(new DefaultCertificateManager(quarantine, group), certificate, uri);
  }

  private static final class CertificateFactory extends RsaSha256CertificateFactory {
    private final List<String> hostnames;

    private CertificateFactory(List<String> hostnames) {
      this.hostnames = hostnames;
    }

    @Override
    protected X509Certificate[] createRsaSha256CertificateChain(KeyPair keyPair) throws Exception {
      var builder =
          new SelfSignedCertificateBuilder(keyPair)
              .setApplicationUri("urn:mtconnect:server:" + UUID.randomUUID())
              .setCommonName("MTConnect OPC UA Server")
              .setOrganization("MTConnect");

      for (String hostname : hostnames) {
        if (hostname.startsWith("[")) {
          builder.addIpAddress(hostname.substring(1, hostname.length() - 1));
        } else if (hostname.matches("[0-9]+(\\.[0-9]+){3}")) {
          builder.addIpAddress(hostname);
        } else {
          builder.addDnsName(hostname);
        }
      }
      return new X509Certificate[] {builder.build()};
    }
  }
}
