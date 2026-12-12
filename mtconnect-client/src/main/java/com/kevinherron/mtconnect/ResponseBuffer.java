package com.kevinherron.mtconnect;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Collect a finite HTTP body without occupying a worker while the network is idle. */
final class ResponseBuffer
    implements HttpResponse.BodyHandler<Void>, HttpResponse.BodySubscriber<Void>, AutoCloseable {
  private final CompletableFuture<Void> body = new CompletableFuture<>();
  private final List<InputStream> blocks = new ArrayList<>();
  private final PollingService service;
  private final long limit;
  private final long timeoutMillis;
  private volatile int status;
  private Flow.Subscription subscription;
  private ScheduledFuture<?> deadline;
  private long started;
  private long allocated;
  private byte[] block;
  private int offset;
  private boolean closed;

  ResponseBuffer(PollingService service, int maxBytes, long timeoutMillis) {
    this.service = service;
    // Permit compression headers and incompressible data. The parser enforces the decoded limit.
    limit = maxBytes + Math.max(1024L, maxBytes / 16L);
    this.timeoutMillis = timeoutMillis;
  }

  @Override
  public HttpResponse.BodySubscriber<Void> apply(HttpResponse.ResponseInfo info) {
    // A failed subscriber completes the request exceptionally, without an HttpResponse.
    status = info.statusCode();
    return this;
  }

  IOException failure(IOException cause) {
    if (status == 0 || status == 200 || cause instanceof HttpTimeoutException) {
      return cause;
    }
    return new AgentException(status, null, cause);
  }

  private void cancelDeadline() {
    if (deadline != null) {
      PollingService.cancelTimer(service.timer, deadline);
      deadline = null;
    }
  }

  @Override
  public CompletableFuture<Void> getBody() {
    return body;
  }

  @Override
  public synchronized void onSubscribe(Flow.Subscription subscription) {
    if (closed || this.subscription != null) {
      subscription.cancel();
      return;
    }
    this.subscription = subscription;
    started = System.nanoTime();
    try {
      deadline =
          service.timer.schedule(
              () -> abort(new HttpTimeoutException("Response body timed out")),
              timeoutMillis,
              TimeUnit.MILLISECONDS);
      subscription.request(Long.MAX_VALUE);
    } catch (RuntimeException e) {
      abort(new IOException("Cannot start response body", e));
    }
  }

  @Override
  public synchronized void onNext(List<ByteBuffer> buffers) {
    if (closed || body.isDone()) return;
    for (ByteBuffer input : buffers) {
      while (input.hasRemaining()) {
        if (block == null || offset == block.length) {
          if (allocated == limit) {
            abort(new MtConnectParseException("Encoded document byte limit exceeded"));
            return;
          }
          // Small heartbeats usually fit in one block. Pack fragmented responses into 8 KiB blocks.
          int target = allocated == 0 ? Math.max(512, input.remaining()) : 8192;
          int size = (int) Math.min(limit - allocated, Math.min(8192, target));
          if (!service.budget.reserve(size, limit)) {
            abort(new IOException("Polling response buffer budget exhausted"));
            return;
          }
          allocated += size;
          if (offset > 0) blocks.add(new ByteArrayInputStream(block));
          block = new byte[size];
          offset = 0;
        }
        int length = Math.min(input.remaining(), block.length - offset);
        input.get(block, offset, length);
        offset += length;
      }
    }
  }

  @Override
  public synchronized void onComplete() {
    if (closed || body.isDone()) return;
    cancelDeadline();
    body.complete(null);
  }

  // Build a view over the blocks only while parsing. A retained handle must not keep the bytes.
  InputStream open() {
    if (block == null) return InputStream.nullInputStream();
    var last = new ByteArrayInputStream(block, 0, offset);
    if (blocks.isEmpty()) return last;
    blocks.add(last);
    return new SequenceInputStream(Collections.enumeration(blocks));
  }

  void checkDeadline() throws HttpTimeoutException {
    if (System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)) {
      throw new HttpTimeoutException("Response body timed out");
    }
  }

  @Override
  public synchronized void onError(Throwable failure) {
    cancelDeadline();
    body.completeExceptionally(failure);
  }

  private synchronized void abort(IOException error) {
    cancelDeadline();
    if (body.completeExceptionally(error) && subscription != null) subscription.cancel();
  }

  @Override
  public synchronized void close() {
    if (closed) return;
    closed = true;
    if (!body.isDone()) abort(new IOException("Response cancelled"));
    service.budget.release(allocated);
    subscription = null;
    blocks.clear();
    block = null;
  }
}
