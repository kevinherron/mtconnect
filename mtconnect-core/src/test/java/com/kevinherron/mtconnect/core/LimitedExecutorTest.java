package com.kevinherron.mtconnect.core;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class LimitedExecutorTest {
  @Test
  void reportsRejectionAndDrainsAcceptedWorkWithoutResubmission() {
    var reject = new AtomicBoolean(true);
    var workers = new ArrayList<Runnable>();
    var ran = new ArrayList<Integer>();
    var limited =
        new LimitedExecutor(
            task -> {
              if (reject.get()) throw new RejectedExecutionException("busy");
              workers.add(task);
            },
            2);

    assertThrows(RejectedExecutionException.class, () -> limited.execute(() -> ran.add(0)));
    reject.set(false);
    limited.execute(() -> ran.add(1));
    limited.execute(() -> ran.add(2));
    reject.set(true);
    limited.execute(() -> ran.add(3));
    limited.execute(
        () -> {
          throw new IllegalStateException("listener failed");
        });
    limited.execute(() -> ran.add(4));

    assertEquals(2, workers.size());
    workers.get(0).run();
    assertEquals(List.of(1, 3, 4), ran);
    workers.get(1).run();
    assertEquals(List.of(1, 3, 4, 2), ran);
    assertThrows(RejectedExecutionException.class, () -> limited.execute(() -> ran.add(5)));
  }
}
