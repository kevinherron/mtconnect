package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.Fixtures.*;
import static com.kevinherron.mtconnect.TestAgent.*;
import static java.math.BigInteger.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class MtConnectClientTest {
  @Test
  void devicePathFilteringAuthAndSequenceRange() throws IOException {
    var requests = new LinkedBlockingQueue<String>();
    try (var agent =
            new TestAgent(
                exchange -> {
                  requests.add(
                      exchange.getRequestHeaders().getFirst("Authorization")
                          + " "
                          + exchange.getRequestURI());
                  send(exchange, 200, HEARTBEAT);
                });
        var client =
            agent
                .client()
                .header("Authorization", "Bearer token")
                .httpClient(HttpClient.newHttpClient())
                .build()) {
      var query = Query.empty().device("A+B /?#").path("//DataItem[@id='M 1&2']");
      client.current(query.at(ONE));
      client.sample(query.from(ZERO).to(TEN).count(8));
      assertEquals(
          "Bearer token /gateway/A%2BB%20%2F%3F%23/current?path=%2F%2FDataItem%5B%40id%3D%27M%201%262%27%5D&at=1",
          requests.remove());
      assertEquals(
          "Bearer token /gateway/A%2BB%20%2F%3F%23/sample?path=%2F%2FDataItem%5B%40id%3D%27M%201%262%27%5D&from=0&to=10&count=8",
          requests.remove());
    }
  }

  @Test
  void malformedHeaderDoesNotExposeCredentials() {
    var builder = MtConnectClient.builder(URI.create("https://example.org"));
    var failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> builder.header("Authorization", "Bearer secret\r\n"));
    assertFalse(failure.getMessage().contains("secret"));
    assertNull(failure.getCause());
  }

  @Test
  void queryParametersAndAssetPaths() {
    var base = URI.create("https://example.org/prefix/");
    Query query = Query.empty();
    assertEquals(
        "https://example.org/prefix/asset/t%201;a%3Bb?removed=true&type=CuttingTool",
        query
            .assetIds("t 1", "a;b")
            .removed(true)
            .type("CuttingTool")
            .uri(base, "assets", false)
            .toASCIIString());
    assertEquals(
        "removed=false&count=100",
        query.removed(false).count(100).uri(base, "assets", false).getRawQuery());
    assertEquals(
        "deviceType=Agent", query.deviceType("Agent").uri(base, "probe", false).getQuery());
    assertEquals("count=-20", query.count(-20).uri(base, "sample", false).getQuery());
    assertEquals(
        "frequency=100",
        query.frequency(Duration.ofMillis(100)).uri(base, "current", true).getQuery());
    assertEquals(
        "interval=0&heartbeat=2000",
        query
            .interval(Duration.ZERO)
            .heartbeat(Duration.ofSeconds(2))
            .uri(base, "sample", true)
            .getQuery());
  }

  @Test
  void invalidQueriesAreRejectedBeforeOpeningAConnection() {
    URI base = URI.create("https://example.org");
    var query = Query.empty();
    assertThrows(
        IllegalArgumentException.class,
        () -> MtConnectClient.builder(URI.create("https://user:pw@example.org")));
    assertThrows(
        IllegalArgumentException.class,
        () -> MtConnectClient.builder(URI.create("https://example.org?t")));
    assertThrows(
        IllegalArgumentException.class, () -> MtConnectClient.builder(base).timeout(Duration.ZERO));
    assertThrows(IllegalArgumentException.class, () -> query.device(".."));
    assertThrows(IllegalArgumentException.class, () -> query.deviceType("controller"));
    assertThrows(IllegalArgumentException.class, () -> query.count(0));
    assertThrows(IllegalArgumentException.class, () -> query.from(ONE.shiftLeft(64)));
    assertThrows(
        IllegalArgumentException.class, () -> query.from(TEN).to(ONE).uri(base, "sample", false));
    assertThrows(
        IllegalArgumentException.class, () -> query.count(-1).to(ONE).uri(base, "sample", false));
    assertThrows(
        IllegalArgumentException.class,
        () -> query.count(-1).interval(Duration.ZERO).uri(base, "sample", true));
    assertThrows(
        IllegalArgumentException.class,
        () -> query.heartbeat(Duration.ofSeconds(1)).uri(base, "sample", true));
    assertThrows(
        IllegalArgumentException.class,
        () -> query.interval(Duration.ZERO).uri(base, "current", true));
    assertThrows(
        IllegalArgumentException.class,
        () -> query.at(ONE).interval(Duration.ofMillis(50)).uri(base, "current", true));
    assertThrows(
        IllegalArgumentException.class, () -> query.assetIds("a").uri(base, "current", false));
    assertThrows(IllegalArgumentException.class, () -> query.count(1).uri(base, "probe", false));
    assertThrows(IllegalArgumentException.class, () -> query.uri(base, "sample", true));
  }

  @Test
  void distinguishesHttpAgentAndDecodingFailures() throws IOException {
    var attempt = new AtomicInteger();
    try (var agent =
            new TestAgent(
                exchange -> {
                  switch (attempt.getAndIncrement()) {
                    case 0 -> send(exchange, 404, RANGE);
                    case 1 -> send(exchange, 200, RANGE);
                    case 2 -> send(exchange, 503, "Maintenance");
                    case 3 -> send(exchange, 200, PROBE);
                    case 4 -> send(exchange, 200, "<xml");
                    default -> send(exchange, 200, HEARTBEAT);
                  }
                });
        var client = agent.client().build()) {
      for (int status : List.of(404, 200)) {
        AgentException error = assertThrows(AgentException.class, client::current);
        assertEquals(status, error.statusCode());
        assertNull(error.errors().header().deviceModelChangeTime());
        assertEquals("OUT_OF_RANGE", error.errors().errors().get(0).code());
      }
      AgentException failure = assertThrows(AgentException.class, client::current);
      assertEquals(503, failure.statusCode());
      assertNull(failure.errors());
      assertInstanceOf(MtConnectParseException.class, failure.getCause());
      assertThrows(MtConnectParseException.class, client::current);
      assertThrows(MtConnectParseException.class, client::current);
      assertThrows(
          MtConnectParseException.class,
          () -> client.streamSample(Query.empty().interval(Duration.ZERO)));
      assertTrue(client.current().observations().isEmpty());
    }
  }

  @Test
  void contentDecodingPrecedesDocumentAndPartLimits() throws IOException {
    var calls = new AtomicInteger();
    try (var agent =
            new TestAgent(
                exchange -> {
                  int count = calls.getAndIncrement();
                  String encoding = count == 0 ? "deflate" : "gzip";
                  String xml =
                      switch (count) {
                        case 0 -> PROBE;
                        case 1 -> RANGE;
                        case 2 -> part(HEARTBEAT).repeat(5);
                        default -> page(100, 99, position(1).repeat(99));
                      };
                  var bytes = new ByteArrayOutputStream();
                  try (var out =
                      encoding.equals("gzip")
                          ? new GZIPOutputStream(bytes)
                          : new DeflaterOutputStream(bytes)) {
                    out.write(xml.getBytes(UTF_8));
                  }
                  exchange.getResponseHeaders().set("Content-Encoding", encoding);
                  if (count == 2) {
                    exchange
                        .getResponseHeaders()
                        .set("Content-Type", "multipart/mixed;boundary=bnd");
                  }
                  exchange.sendResponseHeaders(count == 1 ? 404 : 200, bytes.size());
                  bytes.writeTo(exchange.getResponseBody());
                });
        var client = agent.client().maxDocumentBytes(512).build()) {
      assertEquals("Mill", client.probe().devices().get(0).name());
      assertEquals(
          "OUT_OF_RANGE",
          assertThrows(AgentException.class, client::sample).errors().errors().get(0).code());
      try (var stream = client.streamSample(Query.empty().interval(Duration.ZERO))) {
        for (int i = 0; i < 5; i++) {
          assertTrue(stream.read().observations().isEmpty());
        }
      }
      assertThrows(MtConnectParseException.class, client::sample);
    }
  }

  @Test
  void defaultRequestsUseUnfilteredAgentEndpoints() throws IOException {
    String assets =
        """
        <MTConnectAssets><Header instanceId="1" assetCount="0"/><Assets/></MTConnectAssets>
        """;
    try (var agent =
            new TestAgent(
                exchange -> {
                  String body =
                      switch (exchange.getRequestURI().toString()) {
                        case "/gateway/current" -> page(2, 1, position(1));
                        case "/gateway/sample" -> page(3, 2, position(2));
                        case "/gateway/assets" -> assets;
                        default -> RANGE;
                      };
                  send(exchange, 200, body);
                });
        var client = agent.client().build()) {
      var values = new ArrayList<String>();
      var header = client.readCurrent(Query.empty(), o -> values.add(o.value()));
      assertEquals(List.of("10"), values);
      assertEquals(TWO, header.nextSequence());
      assertEquals("20", client.sample().observations().get(0).value());
      assertTrue(client.assets().assets().isEmpty());
    }
  }

  @Test
  void incrementalReaderUsesWireOrder() throws IOException {
    var values = new ArrayList<String>();
    try (var agent =
            new TestAgent(exchange -> send(exchange, 200, page(3, 2, position(2) + position(1))));
        var client = agent.client().build()) {
      var h = client.readSample(Query.empty(), o -> values.add(o.value()));
      assertEquals(List.of("20", "10"), values);
      assertEquals(3, h.nextSequence().intValueExact());
    }
  }

  @Test
  void multipartHeartbeatAndRecoveryAfterErrorPart() throws IOException {
    String wire = part(HEARTBEAT) + part(page(3, 2, position(2))) + part(RANGE);
    try (var agent = new TestAgent(exchange -> multipart(exchange, wire));
        var client = agent.client().build();
        var stream = client.streamSample(Query.empty().interval(Duration.ZERO))) {
      assertTrue(stream.read().observations().isEmpty());
      assertEquals("20", stream.read().observations().get(0).value());
      assertThrows(AgentException.class, stream::read);
      assertThrows(IOException.class, stream::read);
    }
  }

  @Test
  void currentStreamClosingBoundaryIsNotAHeartbeat() throws IOException {
    try (var agent =
            new TestAgent(exchange -> multipart(exchange, part(HEARTBEAT) + "--bnd--\r\n"));
        var client = agent.client().build();
        var stream = client.streamCurrent(Query.empty().interval(Duration.ofSeconds(1)))) {
      assertTrue(stream.read().observations().isEmpty());
      assertThrows(EOFException.class, stream::read);
    }
  }

  @Test
  void slowBodyIsTimedOutAfterSuccessfulHeaders() throws IOException {
    var started = new CountDownLatch(1);
    try (var agent =
            new TestAgent(
                exchange -> {
                  exchange.sendResponseHeaders(200, 0);
                  exchange.getResponseBody().write('<');
                  exchange.getResponseBody().flush();
                  started.countDown();
                  stall();
                });
        var client = agent.client().timeout(Duration.ofMillis(500)).build()) {
      assertThrows(HttpTimeoutException.class, client::probe);
      assertEquals(0, started.getCount());
    }
  }

  @Test
  void closeReleasesPendingResponseHeaders() throws Exception {
    var started = new CountDownLatch(1);
    try (var agent =
            new TestAgent(
                exchange -> {
                  started.countDown();
                  stall();
                });
        var client = agent.client().build()) {
      var pending =
          CompletableFuture.runAsync(() -> assertThrows(IOException.class, client::probe));
      assertTrue(started.await(3, TimeUnit.SECONDS));
      client.close();
      pending.get(3, TimeUnit.SECONDS);
      assertThrows(IOException.class, client::current);
      assertThrows(
          IllegalStateException.class,
          () -> client.follow(Duration.ofSeconds(1), new AgentListener() {}));
    }
  }

  @Test
  void closeUnblocksStreamReaderAndOtherOperationsRemainUsable() throws Exception {
    try (var agent =
            new TestAgent(
                exchange -> {
                  if (exchange.getRequestURI().getPath().endsWith("/probe")) {
                    send(exchange, 200, PROBE);
                  } else {
                    multipart(exchange, part(HEARTBEAT));
                    stall();
                  }
                });
        var client = agent.client().build();
        var stream = client.streamSample(Query.empty().interval(Duration.ZERO))) {
      stream.read();
      var pending = CompletableFuture.runAsync(() -> assertThrows(IOException.class, stream::read));
      assertEquals(1, client.probe().devices().size());
      stream.close();
      pending.get(3, TimeUnit.SECONDS);
      assertEquals(1, client.probe().devices().size());
    }
  }

  @Test
  void closingOneClientDoesNotDisableAnotherClientsTimeouts() throws IOException {
    try (var agent =
            new TestAgent(
                exchange -> {
                  exchange.sendResponseHeaders(200, 0);
                  exchange.getResponseBody().write('<');
                  exchange.getResponseBody().flush();
                  stall();
                });
        var first = agent.client().timeout(Duration.ofMillis(300)).build();
        var second = agent.client().timeout(Duration.ofMillis(300)).build()) {
      first.close();
      assertThrows(HttpTimeoutException.class, second::probe);
    }
  }

  @Test
  void queryEncodingPreservesRfc3986UnreservedAndEncodesUtf8() {
    assertSame(Query.empty(), Query.empty());
    var base = URI.create("https://example.org");
    assertEquals(
        "https://example.org/dev_1-a.b~c/sample?path=%2F%2FA%5B%40x%3D%27%C3%A9%E6%B2%B9%F0%9F%94%A7%27%5D",
        Query.empty()
            .device("dev_1-a.b~c")
            .path("//A[@x='é油\uD83D\uDD27']")
            .uri(base, "sample", false)
            .toASCIIString());
  }

  private static void stall() {
    try {
      new CountDownLatch(1).await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
