package com.kevinherron.mtconnect.core;

import com.kevinherron.mtconnect.MtConnectClient;
import com.kevinherron.mtconnect.MtConnectXml;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Optional;

/**
 * Settings for one polled agent. The stable ID identifies its subtree, independently of the URL.
 */
public record AgentConfiguration(
    String id, URI url, Duration interval, Duration timeout, int maxDocumentBytes) {

  public static final Duration DEFAULT_INTERVAL = Duration.ofSeconds(1);
  public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(15);
  public static final int DEFAULT_MAX_DOCUMENT_BYTES = MtConnectXml.DEFAULT_MAX_BYTES;

  public AgentConfiguration(String id, URI url) {
    this(id, url, DEFAULT_INTERVAL, DEFAULT_TIMEOUT, DEFAULT_MAX_DOCUMENT_BYTES);
  }

  public AgentConfiguration {
    if (id == null || id.isBlank() || id.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("Expected a nonblank agent ID without control characters");
    }
    checkUrl(url);
    checkDuration("interval", interval);
    checkDuration("timeout", timeout);
    if (maxDocumentBytes < 1) {
      throw new IllegalArgumentException("max-document-bytes must be between 1 and 2147483647");
    }
  }

  private static void checkDuration(String name, Duration value) {
    if (value == null
        || value.compareTo(Duration.ofMillis(1)) < 0
        || value.compareTo(Duration.ofMillis(1L + Integer.MAX_VALUE)) >= 0) {
      throw new IllegalArgumentException(name + " must be between 1 and 2147483647 ms");
    }
  }

  /** Parse a host setting without echoing a malformed URL or embedded credentials in errors. */
  public static URI parseUrl(String value, boolean hasAuthorization) {
    URI url;
    try {
      url = URI.create(value == null ? "" : value);
    } catch (IllegalArgumentException ignored) {
      throw new IllegalArgumentException("Invalid agent URL");
    }
    checkUrl(url);
    if (hasAuthorization) {
      requireHttps(url);
    }
    return url;
  }

  private static void checkUrl(URI url) {
    if (url == null
        || !("http".equals(url.getScheme()) || "https".equals(url.getScheme()))
        || url.getHost() == null
        || url.getRawUserInfo() != null
        || url.getRawQuery() != null
        || url.getRawFragment() != null
        || url.getPort() == 0
        || url.getPort() > 65535) {
      throw new IllegalArgumentException(
          "Expected an HTTP(S) base URL without credentials, query or fragment");
    }
  }

  private static void requireHttps(URI url) {
    if (!"https".equals(url.getScheme())) {
      throw new IllegalArgumentException("Authorization requires HTTPS");
    }
  }

  // Keep credentials out of configuration records, logs and exception messages.
  MtConnectClient createClient(Optional<String> authorization) {
    return clientBuilder(authorization).build();
  }

  MtConnectClient createClient(Optional<String> authorization, HttpClient httpClient) {
    return clientBuilder(authorization).httpClient(httpClient).build();
  }

  private MtConnectClient.Builder clientBuilder(Optional<String> authorization) {
    var builder = MtConnectClient.builder(url).timeout(timeout).maxDocumentBytes(maxDocumentBytes);
    authorization.ifPresent(
        value -> {
          requireHttps(url);
          if (value.isBlank()) {
            throw new IllegalArgumentException("Blank Authorization header");
          }
          builder.header("Authorization", value);
        });
    return builder;
  }
}
