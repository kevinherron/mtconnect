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
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/** Owns the request until headers arrive, then the response body until canceled or consumed. */
final class Exchange implements AutoCloseable {
  private static final int DECODE_BUFFER_SIZE = 8192;
  private static final long MAX_TIMEOUT_MILLIS = Long.MAX_VALUE / 2_000_000L;

  private final Thread owner = Thread.currentThread();
  private final CompletableFuture<HttpResponse<InputStream>> pending;
  private final Consumer<Exchange> release;
  private final ScheduledExecutorService timer;
  private final long timeoutNanos;
  private final AtomicBoolean closed = new AtomicBoolean();
  private final Object deadlineLock = new Object();
  private final Runnable deadlineCallback = this::onDeadline;

  private volatile InputStream decoded;
  private boolean active;
  private boolean armed;
  private boolean timedOut;
  private long deadlineNanos;
  private ScheduledFuture<?> scheduled;

  Exchange(
      CompletableFuture<HttpResponse<InputStream>> pending,
      Consumer<Exchange> release,
      ScheduledExecutorService timer,
      long timeoutMillis) {
    this.pending = pending;
    this.release = release;
    this.timer = timer;
    this.timeoutNanos = Math.min(timeoutMillis, MAX_TIMEOUT_MILLIS) * 1_000_000L;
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
    InputStream stream = decode(response, response.body());
    decoded = stream;
    if (closed.get()) {
      stream.close();
      throw new IOException("Response closed");
    }
    return stream;
  }

  static InputStream decode(HttpResponse<?> response, InputStream raw) throws IOException {
    String encoding = response.headers().firstValue("Content-Encoding").orElse("identity");
    return switch (encoding.trim().toLowerCase(Locale.ROOT)) {
      case "identity" -> raw;
      case "gzip", "x-gzip" -> new GZIPInputStream(raw, DECODE_BUFFER_SIZE);
      case "deflate" -> new DeflateInputStream(raw);
      default -> throw new MtConnectParseException("Unsupported Content-Encoding " + encoding);
    };
  }

  // HttpRequest.timeout stops at the headers when using BodyHandlers.ofInputStream.
  // Reuse one lazily rearming timer task across sequential reads on the same exchange.
  <T> T read(Read<T> read) throws IOException {
    synchronized (deadlineLock) {
      if (closed.get()) {
        throw new IOException("Response closed");
      }
      active = true;
      deadlineNanos = System.nanoTime() + timeoutNanos;
      if (!armed) {
        try {
          scheduled = timer.schedule(deadlineCallback, timeoutNanos, TimeUnit.NANOSECONDS);
          armed = true;
        } catch (RejectedExecutionException e) {
          active = false;
          throw new IOException("Client closed", e);
        }
      }
    }

    boolean finished = false;
    try {
      T result = read.get();
      finished = true;
      if (completeRead()) {
        throw new HttpTimeoutException("Response body timed out");
      }
      return result;
    } catch (IOException e) {
      finished = true;
      if (completeRead()) {
        var timeout = new HttpTimeoutException("Response body timed out");
        timeout.initCause(e);
        throw timeout;
      }
      throw e;
    } finally {
      if (!finished) {
        completeRead();
      }
    }
  }

  private boolean completeRead() {
    synchronized (deadlineLock) {
      active = false;
      return timedOut;
    }
  }

  private void onDeadline() {
    boolean expired;
    synchronized (deadlineLock) {
      if (closed.get() || !active) {
        armed = false;
        scheduled = null;
        return;
      }
      long remaining = deadlineNanos - System.nanoTime();
      if (remaining > 0) {
        try {
          scheduled = timer.schedule(deadlineCallback, remaining, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException ignored) {
          armed = false;
          scheduled = null;
        }
        return;
      }
      timedOut = true;
      armed = false;
      scheduled = null;
      expired = true;
    }
    if (expired) {
      close();
    }
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      ScheduledFuture<?> task;
      synchronized (deadlineLock) {
        task = scheduled;
        scheduled = null;
        armed = false;
      }
      if (task != null) {
        PollingService.cancelTimer(timer, task);
      }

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

  private static final class DeflateInputStream extends InflaterInputStream {
    private final Inflater ownedInflater;
    private final AtomicBoolean ended = new AtomicBoolean();

    DeflateInputStream(InputStream in) {
      this(in, new Inflater());
    }

    private DeflateInputStream(InputStream in, Inflater inflater) {
      super(in, inflater, DECODE_BUFFER_SIZE);
      this.ownedInflater = inflater;
    }

    @Override
    public void close() throws IOException {
      try {
        super.close();
      } finally {
        if (ended.compareAndSet(false, true)) {
          ownedInflater.end();
        }
      }
    }
  }

  interface Read<T> {
    T get() throws IOException;
  }
}
