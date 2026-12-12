package com.kevinherron.mtconnect;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** Owns the request until headers arrive, then the response body until canceled or consumed. */
final class Exchange implements AutoCloseable {
  private final Thread owner = Thread.currentThread();
  private final CompletableFuture<HttpResponse<InputStream>> pending;
  private final Consumer<Exchange> release;
  private final ScheduledExecutorService timer;
  private final long timeoutMillis;
  private final AtomicBoolean closed = new AtomicBoolean();
  private volatile InputStream decoded;

  Exchange(
      CompletableFuture<HttpResponse<InputStream>> pending,
      Consumer<Exchange> release,
      ScheduledExecutorService timer,
      long timeoutMillis) {
    this.pending = pending;
    this.release = release;
    this.timer = timer;
    this.timeoutMillis = timeoutMillis;
  }

  boolean ownedBy(Thread thread) {
    return owner == thread;
  }

  HttpResponse<InputStream> response() throws IOException {
    try {
      return pending.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Request interrupted");
    } catch (CancellationException e) {
      throw new IOException("Request cancelled", e);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof IOException cause) {
        throw cause;
      }
      throw new IOException("Request failed", e.getCause());
    }
  }

  // Construct the decoder under a read deadline. GZIPInputStream reads the header immediately.
  InputStream body(HttpResponse<InputStream> response) throws IOException {
    String encoding = response.headers().firstValue("Content-Encoding").orElse("identity");
    InputStream raw = response.body();
    InputStream stream =
        switch (encoding.trim().toLowerCase(Locale.ROOT)) {
          case "identity" -> raw;
          case "gzip", "x-gzip" -> new GZIPInputStream(raw);
          case "deflate" -> new InflaterInputStream(raw);
          default -> throw new MtConnectParseException("Unsupported Content-Encoding " + encoding);
        };
    decoded = stream;
    if (closed.get()) {
      stream.close();
      throw new IOException("Response closed");
    }
    return stream;
  }

  // HttpRequest.timeout stops at the headers when using BodyHandlers.ofInputStream.
  <T> T read(Read<T> read) throws IOException {
    if (closed.get()) {
      throw new IOException("Response closed");
    }
    var finished = new AtomicBoolean();
    try {
      var deadline =
          timer.schedule(
              () -> {
                if (finished.compareAndSet(false, true)) {
                  close();
                }
              },
              timeoutMillis,
              TimeUnit.MILLISECONDS);
      try {
        T result = read.get();
        if (!finished.compareAndSet(false, true)) {
          throw new HttpTimeoutException("Response body timed out");
        }
        return result;
      } catch (IOException e) {
        if (!finished.compareAndSet(false, true)) {
          var timeout = new HttpTimeoutException("Response body timed out");
          timeout.initCause(e);
          throw timeout;
        }
        throw e;
      } finally {
        deadline.cancel(false);
      }
    } catch (RejectedExecutionException e) {
      throw new IOException("Client closed", e);
    }
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      release.accept(this);
      if (!pending.cancel(true) && !pending.isCompletedExceptionally()) {
        try {
          InputStream body = decoded;
          if (body == null) {
            body = pending.join().body();
          }
          body.close();
        } catch (IOException ignored) {
          // No response can be read after cancellation.
        }
      }
    }
  }

  interface Read<T> {
    T get() throws IOException;
  }
}
