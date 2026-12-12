package com.kevinherron.mtconnect;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;

/** One admission slot covers HTTP, decoding and delivery. Cancellation never targets a thread. */
final class AsyncRequest<T extends MtConnectDocument> implements AgentSubscription {
  private final MtConnectClient client;
  private final HttpRequest request;
  private final Class<T> type;
  private final PollingService.Queue queue;
  private final ResponseBuffer buffer;
  private final BiConsumer<T, IOException> callback;
  private volatile boolean cancelled;
  private volatile CompletableFuture<HttpResponse<Void>> pending;

  AsyncRequest(
      MtConnectClient client,
      HttpRequest request,
      Class<T> type,
      PollingService.Queue queue,
      ResponseBuffer buffer,
      BiConsumer<T, IOException> callback) {
    this.client = client;
    this.request = request;
    this.type = type;
    this.queue = queue;
    this.buffer = buffer;
    this.callback = callback;
  }

  void submit() {
    queue.submit(this);
    if (cancelled) queue.remove(this);
  }

  void start() {
    execute(this::send);
  }

  private void execute(Runnable task) {
    try {
      client.polling().workers.execute(task);
    } catch (RejectedExecutionException e) {
      // Avoid recursive queue draining if the host rejects a whole batch of ready operations.
      var failure = new IOException("Polling executor rejected work", e);
      try {
        client.polling().timer.execute(() -> finish(null, failure));
      } catch (RejectedExecutionException stopped) {
        finish(null, failure);
      }
    }
  }

  private void send() {
    if (cancelled) {
      finish(null, null);
      return;
    }
    try {
      pending = client.send(request, buffer);
    } catch (RuntimeException failure) {
      finish(null, new IOException("Unable to send request", failure));
      return;
    }
    if (cancelled) pending.cancel(true);
    pending.whenComplete((response, error) -> execute(() -> receive(response, error)));
  }

  private void receive(HttpResponse<Void> response, Throwable error) {
    T document = null;
    IOException failure = null;
    if (!cancelled) {
      if (error != null) {
        while (error instanceof CompletionException && error.getCause() != null)
          error = error.getCause();
        failure =
            buffer.failure(
                error instanceof IOException cause
                    ? cause
                    : new IOException("Request failed", error));
      } else {
        try {
          document = client.decode(response, buffer, type);
        } catch (IOException e) {
          failure = e;
        } catch (RuntimeException e) {
          failure = new IOException("Unable to decode response", e);
        }
      }
    }
    finish(document, failure);
  }

  private void finish(T document, IOException failure) {
    try {
      pending = null;
      buffer.close();
      if (!cancelled) callback.accept(document, failure);
    } finally {
      client.release(this);
      queue.release();
    }
  }

  @Override
  public void close() {
    cancelled = true;
    queue.remove(this);
    client.release(this);
    var future = pending;
    if (future != null) future.cancel(true);
  }
}
