package com.kevinherron.mtconnect.core;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Limit concurrency on a borrowed pool. Accepted workers drain the backlog themselves. */
final class LimitedExecutor implements Executor {
  private static final Logger logger = LoggerFactory.getLogger(LimitedExecutor.class);

  private final Executor host;
  private final int parallelism;
  private final ArrayDeque<Runnable> waiting = new ArrayDeque<>();
  private int active;

  LimitedExecutor(Executor host, int parallelism) {
    this.host = Objects.requireNonNull(host);
    if (parallelism < 1) throw new IllegalArgumentException("Expected positive parallelism");
    this.parallelism = parallelism;
  }

  @Override
  public synchronized void execute(Runnable command) {
    Objects.requireNonNull(command);
    if (active == parallelism) {
      waiting.addLast(command);
      return;
    }

    // Serialize admission with submission. No caller can queue behind a rejected worker.
    active++;
    try {
      host.execute(() -> drain(command));
    } catch (RuntimeException | Error failure) {
      active--;
      throw failure;
    }
  }

  private void drain(Runnable command) {
    while (command != null) {
      try {
        command.run();
      } catch (RuntimeException | Error failure) {
        // A failed callback must not strand later tasks already accepted by this executor.
        logger.error("Uncaught exception in MTConnect worker", failure);
      }

      synchronized (this) {
        command = waiting.pollFirst();
        if (command == null) active--;
      }
    }
  }
}
