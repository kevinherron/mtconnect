package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.TestAgent.send;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class PollingServiceTest {
  private static final String EMPTY =
      "<MTConnectAssets><Header instanceId=\"1\"/><Assets/></MTConnectAssets>";

  private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private final PollingService service = new PollingService(worker, timer);

  @AfterEach
  void stop() {
    timer.shutdownNow();
    worker.shutdownNow();
  }

  @ParameterizedTest
  @ValueSource(strings = {"gzip", "deflate"})
  void chunkedBodiesHonorHeadersAndDecodedLimits(String encoding) throws Exception {
    var received = new LinkedBlockingQueue<String>();
    var results = new LinkedBlockingQueue<Object>();
    var calls = new AtomicInteger();
    try (var agent =
            new TestAgent(
                exchange -> {
                  received.add(
                      exchange.getRequestURI()
                          + " "
                          + exchange.getRequestHeaders().getFirst("X-Test"));
                  exchange.getResponseHeaders().add("Content-Encoding", encoding);
                  exchange.sendResponseHeaders(200, 0);
                  try (var out =
                      encoding.equals("gzip")
                          ? new GZIPOutputStream(exchange.getResponseBody())
                          : new DeflaterOutputStream(exchange.getResponseBody())) {
                    if (calls.getAndIncrement() == 0) out.write(" ".repeat(4096).getBytes(UTF_8));
                    out.write(EMPTY.getBytes(UTF_8));
                  }
                });
        var client =
            agent
                .client()
                .pollingService(service)
                .header("X-Test", "fixture")
                .maxDocumentBytes(256)
                .build()) {
      client.assetsAsync(15, (assets, error) -> results.add(error == null ? assets : error));
      assertEquals("/gateway/assets?count=15 fixture", received.poll(3, SECONDS));
      assertInstanceOf(MtConnectParseException.class, results.poll(3, SECONDS));
      client.assetsAsync(1, (assets, error) -> results.add(error == null ? assets : error));
      assertInstanceOf(Assets.class, results.poll(3, SECONDS));
    }
  }

  @Test
  void stalledBodyLeavesTheOnlyWorkerAvailableAndTimesOut() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var failure = new LinkedBlockingQueue<IOException>();
    try (var agent =
            new TestAgent(
                exchange -> {
                  exchange.sendResponseHeaders(200, 0);
                  exchange.getResponseBody().write('<');
                  exchange.getResponseBody().flush();
                  entered.countDown();
                  await(release);
                });
        var client =
            agent.client().pollingService(service).timeout(Duration.ofMillis(500)).build()) {
      client.assetsAsync(1, (assets, error) -> failure.add(error));
      assertTrue(entered.await(3, SECONDS));
      assertFalse(worker.submit(() -> Thread.currentThread().isInterrupted()).get(1, SECONDS));
      assertInstanceOf(HttpTimeoutException.class, failure.poll(3, SECONDS));
    } finally {
      release.countDown();
    }
  }

  @Test
  void cancellationFreesAnActiveSlotAndRemovesQueuedRequests() throws Exception {
    var entered = new CountDownLatch(8);
    var release = new CountDownLatch(1);
    var results = new LinkedBlockingQueue<String>();
    var queries = new LinkedBlockingQueue<String>();
    try (var agent =
            new TestAgent(
                exchange -> {
                  String query = exchange.getRequestURI().getQuery();
                  queries.add(query);
                  if (query.equals("count=1")) {
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody().write('<');
                    exchange.getResponseBody().flush();
                    entered.countDown();
                    await(release);
                  } else {
                    send(exchange, 200, EMPTY);
                  }
                });
        var client = agent.client().pollingService(service).build()) {
      var handles = new ArrayList<AgentSubscription>();
      for (int i = 0; i < 8; i++) {
        handles.add(client.assetsAsync(1, (assets, error) -> results.add("old")));
      }
      assertTrue(entered.await(5, SECONDS));
      queries.clear();
      client.assetsAsync(2, (assets, error) -> results.add("cancelled")).close();
      client.assetsAsync(3, (assets, error) -> results.add(assets == null ? "error" : "new"));
      handles.get(0).close();
      assertEquals("count=3", queries.poll(3, SECONDS));
      assertEquals("new", results.poll(3, SECONDS));
      handles.forEach(AgentSubscription::close);
    } finally {
      release.countDown();
    }
  }

  @Test
  void responseBudgetIsReturnedOnFailureAndCancellation() throws Exception {
    var subscription =
        new Flow.Subscription() {
          public void request(long n) {}

          public void cancel() {}
        };
    long capacity = 128L << 20;
    assertTrue(service.budget.reserve((int) capacity - 512, 1024));
    try (var buffer = new ResponseBuffer(service, 2048, 5000)) {
      buffer.onSubscribe(subscription);
      buffer.onNext(List.of(ByteBuffer.allocate(512)));
      assertFalse(service.budget.reserve(1, 1024));
      buffer.onNext(List.of(ByteBuffer.allocate(1)));
      assertTrue(buffer.getBody().isCompletedExceptionally());
    }
    try (var buffer = new ResponseBuffer(service, 2048, 5000)) {
      buffer.onSubscribe(subscription);
      buffer.onNext(List.of(ByteBuffer.allocate(512)));
      assertFalse(buffer.getBody().isDone());
    }
    assertTrue(service.budget.reserve(512, 1024));
    service.budget.release(capacity);
    assertTrue(timer.getQueue().isEmpty());
  }

  @Test
  void rejectsAnOversizedWireBodyAndReusesTheSlot() throws Exception {
    var attempts = new AtomicInteger();
    var results = new LinkedBlockingQueue<Object>();
    try (var agent =
            new TestAgent(
                exchange -> {
                  exchange.sendResponseHeaders(200, 0);
                  String xml = attempts.getAndIncrement() == 0 ? " ".repeat(4096) : EMPTY;
                  exchange.getResponseBody().write(xml.getBytes(UTF_8));
                });
        var client = agent.client().pollingService(service).maxDocumentBytes(256).build()) {
      client.assetsAsync(1, (assets, error) -> results.add(error == null ? assets : error));
      var failure = assertInstanceOf(MtConnectParseException.class, results.poll(3, SECONDS));
      assertEquals("Encoded document byte limit exceeded", failure.getMessage());
      client.assetsAsync(1, (assets, error) -> results.add(error == null ? assets : error));
      assertInstanceOf(Assets.class, results.poll(3, SECONDS));
    }
  }

  @Test
  void completedRequestsRemoveOnlyTheirOwnDeadlinesFromBorrowedTimer() throws Exception {
    var unrelated = timer.schedule(() -> {}, 1, TimeUnit.HOURS);
    unrelated.cancel(false);
    var live = timer.schedule(() -> {}, 1, TimeUnit.HOURS);
    try (var agent = new TestAgent(exchange -> send(exchange, 200, EMPTY));
        var client = agent.client().pollingService(service).timeout(Duration.ofHours(1)).build()) {
      var results = new LinkedBlockingQueue<Object>();
      for (int i = 0; i < 100; i++) {
        client.assetsAsync(1, (assets, error) -> results.add(error == null ? assets : error));
      }
      for (int i = 0; i < 100; i++) {
        assertInstanceOf(Assets.class, results.poll(3, SECONDS));
      }
      client.assets();
    }
    assertFalse(timer.getRemoveOnCancelPolicy());
    assertFalse(live.isCancelled());
    assertEquals(2, timer.getQueue().size());
    assertTrue(timer.getQueue().contains(unrelated));
    assertTrue(timer.getQueue().contains(live));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void failedErrorBodyRetainsHttpStatus(boolean truncate) throws Exception {
    try (var agent =
            new TestAgent(
                exchange -> {
                  exchange.sendResponseHeaders(503, 4096);
                  exchange.getResponseBody().write(new byte[truncate ? 1 : 4096]);
                });
        var client = agent.client().pollingService(service).maxDocumentBytes(256).build()) {
      var results = new LinkedBlockingQueue<IOException>();
      client.assetsAsync(1, (assets, error) -> results.add(error));
      var failure = assertInstanceOf(AgentException.class, results.poll(3, SECONDS));
      assertEquals(503, failure.statusCode());
      assertNull(failure.errors());
      assertInstanceOf(IOException.class, failure.getCause());
      if (!truncate) {
        assertEquals("Encoded document byte limit exceeded", failure.getCause().getMessage());
      }
      assertTrue(timer.getQueue().isEmpty());
    }
  }

  @Test
  void emptyErrorRetainsHttpStatus() throws Exception {
    try (var agent = new TestAgent(exchange -> exchange.sendResponseHeaders(503, -1));
        var client = agent.client().pollingService(service).build()) {
      var results = new LinkedBlockingQueue<IOException>();
      client.assetsAsync(1, (assets, error) -> results.add(error));
      var failure = assertInstanceOf(AgentException.class, results.poll(3, SECONDS));
      assertEquals(503, failure.statusCode());
    }
  }

  @Test
  void largeBodySpansMultipleBlocks() throws Exception {
    try (var agent = new TestAgent(exchange -> send(exchange, 200, " ".repeat(50000) + EMPTY));
        var client = agent.client().pollingService(service).build()) {
      var results = new LinkedBlockingQueue<Object>();
      client.assetsAsync(1, (assets, error) -> results.add(error == null ? assets : error));
      assertInstanceOf(Assets.class, results.poll(3, SECONDS));
    }
  }

  @Test
  void rejectedSubmissionsReleaseEverySlot() throws Exception {
    var rejecting =
        new PollingService(
            task -> {
              throw new RejectedExecutionException();
            },
            timer);
    var failures = new LinkedBlockingQueue<IOException>();
    try (var agent = new TestAgent(exchange -> fail("Unexpected HTTP request"));
        var client = agent.client().pollingService(rejecting).build()) {
      for (int i = 0; i < 16; i++) {
        client.assetsAsync(1, (assets, error) -> failures.add(error));
        assertInstanceOf(RejectedExecutionException.class, failures.poll(1, SECONDS).getCause());
      }
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(10, SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
