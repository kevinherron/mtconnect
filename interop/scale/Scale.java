import com.kevinherron.mtconnect.core.AgentConfiguration;
import com.kevinherron.mtconnect.core.MtConnectRuntime;
import com.kevinherron.opcua.mtconnect.ConnectionState;
import com.kevinherron.opcua.mtconnect.MtConnectBinding;
import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.eclipse.milo.opcua.stack.core.security.DefaultCertificateManager;
import org.eclipse.milo.opcua.stack.core.security.FileBasedCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;

/** Measure the production runtime, including the installed Milo nodes, in its own JVM. */
class Scale {
  private static final OperatingSystemMXBean OS =
      (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

  public static void main(String[] args) throws Exception {
    run(args, new MtConnectRuntime());
  }

  static void run(String[] args, MtConnectRuntime runtime) throws Exception {
    var endpoint = EndpointConfig.newBuilder().setBindAddress("127.0.0.1").setBindPort(0).build();
    var directory = Files.createDirectories(Path.of("interop/target/scale/quarantine"));
    var config =
        OpcUaServerConfig.builder()
            .setCertificateManager(
                new DefaultCertificateManager(
                    new FileBasedCertificateQuarantine(directory.toFile())))
            .setEndpoints(Set.of(endpoint))
            .build();
    var server =
        new OpcUaServer(
            config,
            profile -> new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()));
    try (runtime) {
      runtime.bind(server);
      server.startup().join();
      run(server, runtime, args);
    } finally {
      server.shutdown().join();
      Stack.releaseSharedResources();
    }
  }

  private static void run(OpcUaServer server, MtConnectRuntime runtime, String[] args)
      throws Exception {
    int items = Integer.parseInt(args[0]);
    int rate = Integer.parseInt(args[1]);
    int interval = Integer.parseInt(args[2]);
    int seconds = Integer.parseInt(args[3]);
    String[] ports = args[4].split(",");
    int slow = Integer.parseInt(args[6]);
    var agents = new ArrayList<MtConnectRuntime.Agent>();
    long start = System.nanoTime();
    for (String port : ports) {
      var url = URI.create("http://127.0.0.1:" + port);
      var config =
          new AgentConfiguration(
              "a" + port,
              url,
              Duration.ofMillis(interval),
              AgentConfiguration.DEFAULT_TIMEOUT,
              AgentConfiguration.DEFAULT_MAX_DOCUMENT_BYTES);
      agents.add(runtime.register(config));
    }
    runtime.start();
    while (agents.stream().anyMatch(a -> a.state() != ConnectionState.CONNECTED)) {
      if (agents.stream()
          .anyMatch(
              a ->
                  a.state() == ConnectionState.DISCONNECTED
                      || a.state() == ConnectionState.STOPPED)) {
        throw new IllegalStateException("Agent failed to synchronize");
      }
      if (elapsed(start) > 90) {
        throw new IllegalStateException(
            "Only "
                + agents.stream().filter(a -> a.state() == ConnectionState.CONNECTED).count()
                + " connected after 90s");
      }
      Thread.sleep(10);
    }
    double startup = elapsed(start);
    var cursors = new UaVariableNode[ports.length];
    var positions = new UaVariableNode[ports.length];
    for (int i = 0; i < ports.length; i++) {
      String path = "agent/a" + ports[i];
      cursors[i] = variable(server, path + "/property/NextSequence");
      positions[i] = variable(server, path + "/device/machine/item/x0");
    }

    Thread.sleep(3000);
    System.gc();
    long heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();

    // Give the followers time to drain any backlog accumulated during the full collection.
    Thread.sleep(2L * interval);
    long cpu = OS.getProcessCpuTime();
    long begin = System.nanoTime();
    long[] initial = Arrays.stream(cursors).mapToLong(Scale::number).toArray();

    // Sample cursor age throughout the window to avoid measuring just one phase of the poll.
    long[] last = new long[ports.length];
    int samples = seconds * 10;
    int healthy = ports.length - slow;
    long[] lag = new long[samples * healthy];
    for (int j = 0; j < samples; j++) {
      Thread.sleep(100);
      for (int i = 0; i < ports.length; i++) {
        last[i] = number(cursors[i]);
        if (i >= slow) {
          lag[j * healthy + i - slow] =
              System.currentTimeMillis() - (long) ((last[i] - 1) * 1000.0 / rate);
        }
      }
    }
    double duration = elapsed(begin);
    double cores = (OS.getProcessCpuTime() - cpu) / 1e9 / duration;
    long total = 0;
    for (int i = 0; i < ports.length; i++) {
      if (agents.get(i).state() != ConnectionState.CONNECTED || last[i] <= initial[i]) {
        throw new IllegalStateException("Stopped advancing on port " + ports[i]);
      }
      // x0 has the last sequence divisible by items. A new page may already be arriving.
      long expected = (last[i] - 1) / items * items;
      if (number(positions[i]) < expected) {
        throw new IllegalStateException("Stale Position on port " + ports[i]);
      }
      total += last[i] - initial[i];
    }
    Arrays.sort(lag);
    System.out.printf("host=%s slow=%d ", args[5], slow);
    System.out.printf(
        Locale.ROOT,
        "agents=%d items/agent=%d rate/agent=%d poll_ms=%d connected_s=%.2f heap_MiB=%.1f"
            + " threads=%d cpu_cores=%.2f obs_s=%.0f lag_p95_ms=%d lag_max_ms=%d%s%n",
        ports.length,
        items,
        rate,
        interval,
        startup,
        heap / 1048576.0,
        ManagementFactory.getThreadMXBean().getThreadCount(),
        cores,
        total / duration,
        lag[(int) Math.ceil(lag.length * 0.95) - 1],
        lag[lag.length - 1],
        peakMemory());
  }

  private static String peakMemory() throws java.io.IOException {
    Path status = Path.of("/proc/self/status");
    if (Files.isReadable(status)) {
      for (String line : Files.readAllLines(status)) {
        if (line.startsWith("VmHWM:")) {
          long kib = Long.parseLong(line.split("\\s+")[1]);
          return " peak_rss_MiB=" + kib / 1024;
        }
      }
    }
    return "";
  }

  private static double elapsed(long start) {
    return (System.nanoTime() - start) / 1e9;
  }

  private static UaVariableNode variable(OpcUaServer server, String path) {
    var index = server.getNamespaceTable().getIndex(MtConnectBinding.NAMESPACE_URI);
    var id = new NodeId(index, path);
    return (UaVariableNode) server.getAddressSpaceManager().getManagedNode(id).orElseThrow();
  }

  private static long number(UaVariableNode node) {
    var value = node.getValue();
    if (!value.statusCode().isGood()) {
      throw new IllegalStateException(node.getNodeId() + " " + value.statusCode());
    }
    return ((Number) value.value().value()).longValue();
  }
}
