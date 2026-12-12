package com.kevinherron.ignition.mtconnect;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** Retry assertions against asynchronously updated state. Keep the last mismatch on timeout. */
final class Await {
  @FunctionalInterface
  interface Check {
    void run() throws Exception;
  }

  static void until(Duration timeout, Check check) throws Exception {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (true) {
      try {
        check.run();
        return;
      } catch (AssertionError error) {
        if (System.nanoTime() >= deadline) throw error;
        TimeUnit.MILLISECONDS.sleep(100);
      }
    }
  }
}
