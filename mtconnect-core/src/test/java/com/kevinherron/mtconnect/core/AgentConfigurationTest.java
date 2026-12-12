package com.kevinherron.mtconnect.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.kevinherron.mtconnect.MtConnectXml;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class AgentConfigurationTest {
  private static final URI URL = URI.create("http://localhost:5000/agents/mill");
  private static final Duration SECOND = Duration.ofSeconds(1);

  @Test
  void preservesStandaloneDefaultsAndAcceptsHostDeviceNames() {
    var config = new AgentConfiguration("Plant 1 / Mill", URL);
    assertEquals("Plant 1 / Mill", config.id());
    assertEquals(URL, config.url());
    assertEquals(SECOND, config.interval());
    assertEquals(Duration.ofSeconds(15), config.timeout());
    assertEquals(MtConnectXml.DEFAULT_MAX_BYTES, config.maxDocumentBytes());
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {" ", "mill\n2", "mill\u007f"})
  void rejectsMissingOrUnsafeIdentities(String id) {
    assertThrows(IllegalArgumentException.class, () -> new AgentConfiguration(id, URL));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "//mill",
        "file:///mill",
        "http:/mill",
        "http://mill:0",
        "http://mill:65536",
        "https://user:secret@mill",
        "https://mill?token=secret",
        "https://mill#secret"
      })
  void rejectsAmbiguousEndpointsWithoutEchoingCredentials(String input) {
    var error =
        assertThrows(
            IllegalArgumentException.class, () -> new AgentConfiguration("a", URI.create(input)));
    assertFalse(error.getMessage().contains("secret"));
  }

  @Test
  void checksBoundsWithoutOverflowingOnLargeDurations() {
    var min = Duration.ofMillis(1);
    var max = Duration.ofMillis(Integer.MAX_VALUE);
    new AgentConfiguration("a", URL, min, max, 1);
    new AgentConfiguration("a", URL, max, min, Integer.MAX_VALUE);

    for (var duration :
        new Duration[] {
          null,
          Duration.ZERO,
          min.minusNanos(1),
          max.plusMillis(1),
          Duration.ofSeconds(Long.MAX_VALUE)
        }) {
      assertThrows(
          IllegalArgumentException.class,
          () -> new AgentConfiguration("a", URL, duration, SECOND, 1));
      assertThrows(
          IllegalArgumentException.class,
          () -> new AgentConfiguration("a", URL, SECOND, duration, 1));
    }
    assertThrows(
        IllegalArgumentException.class, () -> new AgentConfiguration("a", URL, SECOND, SECOND, 0));
  }

  @Test
  @Timeout(5)
  void clientUsesTheConfiguredTimeout() throws Exception {
    // Accept connections at the kernel level but never send HTTP response headers.
    try (var socket = new ServerSocket()) {
      socket.bind(new InetSocketAddress("127.0.0.1", 0));
      var url = URI.create("http://127.0.0.1:" + socket.getLocalPort());
      var config = new AgentConfiguration("mill", url, SECOND, Duration.ofMillis(200), 4096);
      try (var client = config.createClient(Optional.empty())) {
        assertThrows(HttpTimeoutException.class, client::probe);
      }

      var shared = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
      try (var client = config.createClient(Optional.empty(), shared)) {
        assertThrows(HttpTimeoutException.class, client::probe);
      }
    }
  }

  @Test
  void credentialsRequireHttpsAndStayOutOfErrors() {
    var plain = new AgentConfiguration("a", URL);
    assertThrows(
        IllegalArgumentException.class,
        () -> plain.createClient(Optional.of("Bearer secret")).close());

    var secure = new AgentConfiguration("a", URI.create("https://mill"));
    assertThrows(
        IllegalArgumentException.class, () -> secure.createClient(Optional.of(" ")).close());
    var error =
        assertThrows(
            IllegalArgumentException.class,
            () -> secure.createClient(Optional.of("Bearer secret\n")).close());
    assertFalse(error.getMessage().contains("secret"));
    assertNull(error.getCause());
  }
}
