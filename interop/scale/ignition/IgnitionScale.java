import com.inductiveautomation.ignition.gateway.opcua.server.api.OpcUa;
import com.kevinherron.mtconnect.core.MtConnectRuntime;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Exercise the module's actual executors in the isolated lab JVM, without a running Gateway. */
class IgnitionScale {
  public static void main(String[] args) throws Exception {
    var executor = OpcUa.SHARED_EXECUTOR;
    var scheduler = OpcUa.SHARED_SCHEDULED_EXECUTOR;
    long baseline = cancelledTimers(scheduler);
    Scale.run(args, new MtConnectRuntime(executor, scheduler));

    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.getName().startsWith("mtconnect-")) {
        throw new AssertionError("Private driver worker: " + thread.getName());
      }
    }

    // Closing the binding must leave both pools available to other drivers.
    String worker =
        executor.submit(() -> Thread.currentThread().getName()).get(5, TimeUnit.SECONDS);
    String timer =
        scheduler
            .schedule(() -> Thread.currentThread().getName(), 0, TimeUnit.MILLISECONDS)
            .get(5, TimeUnit.SECONDS);
    long cancelled = cancelledTimers(scheduler);
    System.out.printf(
        "after_close worker=%s scheduler=%s cancelled_timers=%d%n", worker, timer, cancelled);
    if (cancelled > baseline) {
      throw new AssertionError(
          "Cancelled tasks left on the shared scheduler: " + (cancelled - baseline));
    }
  }

  private static long cancelledTimers(ScheduledExecutorService scheduler) {
    if (!(scheduler instanceof ScheduledThreadPoolExecutor pool)) {
      throw new AssertionError("Cannot inspect scheduler: " + scheduler.getClass());
    }
    return pool.getQueue().stream()
        .filter(task -> task instanceof Future<?> future && future.isCancelled())
        .count();
  }
}
