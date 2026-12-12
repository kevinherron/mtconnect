package com.kevinherron.mtconnect;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.DeflaterOutputStream;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class ExchangeTest {
  private ScheduledThreadPoolExecutor executor;
  private AtomicInteger schedules;
  private ScheduledExecutorService countingTimer;

  @BeforeEach
  void setUp() {
    executor = new ScheduledThreadPoolExecutor(1);
    executor.setRemoveOnCancelPolicy(true);
    schedules = new AtomicInteger();
    countingTimer =
        new ScheduledThreadPoolExecutor(1) {
          @Override
          public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            schedules.incrementAndGet();
            return executor.schedule(command, delay, unit);
          }
        };
  }

  @AfterEach
  void tearDown() {
    countingTimer.shutdownNow();
    executor.shutdownNow();
  }

  @Test
  void rapidSequentialReadsReuseSingleTimerSchedule() throws IOException {
    var closed = new AtomicInteger();
    var exchange =
        new Exchange(
            CompletableFuture.completedFuture(response(InputStream.nullInputStream(), "identity")),
            ignored -> closed.incrementAndGet(),
            countingTimer,
            5_000);
    try (exchange) {
      for (int i = 0; i < 200; i++) {
        int expected = i;
        assertEquals(expected, exchange.read(() -> expected));
      }
      assertEquals(1, schedules.get());
      assertEquals(0, closed.get());
    }
    assertEquals(1, closed.get());
  }

  @Test
  void idlePeriodDisarmsWithoutClosingAndNextReadRearmsAndTimesOut() throws Exception {
    var bodyClosed = new CountDownLatch(1);
    var blockingBody =
        new InputStream() {
          @Override
          public int read() throws IOException {
            try {
              bodyClosed.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            throw new IOException("stream closed");
          }

          @Override
          public void close() {
            bodyClosed.countDown();
          }
        };

    try (var exchange =
        new Exchange(
            CompletableFuture.completedFuture(response(blockingBody, "identity")),
            ignored -> {},
            countingTimer,
            60)) {
      assertEquals("first", exchange.read(() -> "first"));
      // Wait past the first timer firing while idle; exchange must remain open.
      Thread.sleep(120);
      assertEquals("second", exchange.read(() -> "second"));
      assertTrue(schedules.get() >= 2);

      // Next read stalls past deadline -> must close body and throw HttpTimeoutException.
      assertThrows(HttpTimeoutException.class, () -> exchange.read(blockingBody::read));
      assertEquals(0, bodyClosed.getCount());
    }
  }

  @Test
  void activeReadAcrossInitialTimerRearmsAndCompletesWhenWithinExtendedDeadline() throws Exception {
    try (var exchange =
        new Exchange(
            CompletableFuture.completedFuture(response(InputStream.nullInputStream(), "identity")),
            ignored -> {},
            countingTimer,
            120)) {
      assertEquals("fast", exchange.read(() -> "fast"));
      // Wait 70ms (still before 120ms initial timer), then run a 90ms read whose deadline is
      // +120ms.
      Thread.sleep(70);
      String result =
          exchange.read(
              () -> {
                try {
                  Thread.sleep(90);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                return "ok";
              });
      assertEquals("ok", result);
      assertTrue(schedules.get() >= 2);
    }
  }

  @Test
  void externalCloseDuringReadThrowsIOExceptionNotTimeout() throws Exception {
    var entered = new CountDownLatch(1);
    var bodyClosed = new CountDownLatch(1);
    var blockingBody =
        new InputStream() {
          @Override
          public int read() throws IOException {
            entered.countDown();
            try {
              bodyClosed.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            throw new IOException("closed externally");
          }

          @Override
          public void close() {
            bodyClosed.countDown();
          }
        };

    var exchange =
        new Exchange(
            CompletableFuture.completedFuture(response(blockingBody, "identity")),
            ignored -> {},
            countingTimer,
            5_000);
    var pending =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                exchange.read(blockingBody::read);
                return null;
              } catch (IOException e) {
                return e;
              }
            });

    assertTrue(entered.await(3, TimeUnit.SECONDS));
    exchange.close();
    IOException failure = pending.get(3, TimeUnit.SECONDS);
    assertNotNull(failure);
    assertFalse(failure instanceof HttpTimeoutException);
    assertEquals("closed externally", failure.getMessage());
  }

  @Test
  void deflateBodyHandlesPayloadsLargerThanDecodeBuffer() throws IOException {
    String payload = "MTConnect-deflate-payload-".repeat(1000);
    var compressed = new ByteArrayOutputStream();
    try (var out = new DeflaterOutputStream(compressed)) {
      out.write(payload.getBytes(StandardCharsets.UTF_8));
    }

    var httpResponse = response(new ByteArrayInputStream(compressed.toByteArray()), "deflate");
    try (var exchange =
        new Exchange(
            CompletableFuture.completedFuture(httpResponse), ignored -> {}, countingTimer, 5_000)) {
      try (InputStream decoded = exchange.body(httpResponse)) {
        String actual = new String(decoded.readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(payload, actual);
      }
    }
  }

  private static HttpResponse<InputStream> response(InputStream body, String encoding) {
    HttpHeaders headers =
        HttpHeaders.of(Map.of("Content-Encoding", List.of(encoding)), (k, v) -> true);
    return new HttpResponse<>() {
      @Override
      public int statusCode() {
        return 200;
      }

      @Override
      public HttpRequest request() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1/")).build();
      }

      @Override
      public Optional<HttpResponse<InputStream>> previousResponse() {
        return Optional.empty();
      }

      @Override
      public HttpHeaders headers() {
        return headers;
      }

      @Override
      public InputStream body() {
        return body;
      }

      @Override
      public Optional<SSLSession> sslSession() {
        return Optional.empty();
      }

      @Override
      public URI uri() {
        return URI.create("http://127.0.0.1/");
      }

      @Override
      public HttpClient.Version version() {
        return HttpClient.Version.HTTP_1_1;
      }
    };
  }
}
