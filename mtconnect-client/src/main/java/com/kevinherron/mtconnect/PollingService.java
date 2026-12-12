package com.kevinherron.mtconnect;

import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared admission limits for finite requests. Supply a processing executor and a scheduler. Their
 * owner must keep both running until all clients using this service have closed.
 */
public final class PollingService {
  final Executor workers;
  final ScheduledExecutorService timer;
  final Queue synchronization = new Queue(16);
  final Queue samples = new Queue(128);
  final Queue inventories = new Queue(8);
  final Budget budget = new Budget(128L << 20);

  public PollingService(Executor workers, ScheduledExecutorService timer) {
    this.workers = Objects.requireNonNull(workers);
    this.timer = Objects.requireNonNull(timer);
  }

  /** Cancel one timer without changing the host's removal policy or purging other tasks. */
  public static void cancelTimer(ScheduledExecutorService timer, ScheduledFuture<?> task) {
    if (task.cancel(false)
        && timer instanceof ScheduledThreadPoolExecutor pool
        && !pool.getRemoveOnCancelPolicy()
        && task instanceof Runnable scheduled) {
      pool.remove(scheduled);
    }
  }

  // Direct client users share daemon workers. Hosts inject their own service instead.
  static final class Defaults {
    static final PollingService INSTANCE = create();

    private static PollingService create() {
      var timer = new ScheduledThreadPoolExecutor(1, task -> daemon(task, "mtconnect-timer"));
      timer.setRemoveOnCancelPolicy(true);
      var ids = new AtomicInteger();
      var workers =
          Executors.newFixedThreadPool(
              8, task -> daemon(task, "mtconnect-poll-" + ids.incrementAndGet()));
      return new PollingService(workers, timer);
    }

    private static Thread daemon(Runnable task, String name) {
      var thread = new Thread(task, name);
      thread.setDaemon(true);
      return thread;
    }
  }

  // One queued entry per operation. Never wait on a permit or submit work under the queue lock.
  static final class Queue {
    private final LinkedHashSet<AsyncRequest<?>> waiting = new LinkedHashSet<>();
    private int available;

    Queue(int limit) {
      available = limit;
    }

    void submit(AsyncRequest<?> request) {
      synchronized (this) {
        if (available == 0) {
          waiting.add(request);
          return;
        }
        available--;
      }
      request.start();
    }

    synchronized void remove(AsyncRequest<?> request) {
      waiting.remove(request);
    }

    void release() {
      AsyncRequest<?> next;
      synchronized (this) {
        if (waiting.isEmpty()) {
          available++;
          return;
        }
        var iterator = waiting.iterator();
        next = iterator.next();
        iterator.remove();
      }
      next.start();
    }
  }

  // Account for allocated wire buffers until decoding finishes. A larger configured document
  // can use the entire budget, but never multiplies it by the number of active requests.
  static final class Budget {
    private final long limit;
    private long used;

    Budget(long limit) {
      this.limit = limit;
    }

    synchronized boolean reserve(int size, long documentLimit) {
      if (used + size > Math.max(limit, documentLimit)) return false;
      used += size;
      return true;
    }

    synchronized void release(long size) {
      used -= size;
    }
  }
}
