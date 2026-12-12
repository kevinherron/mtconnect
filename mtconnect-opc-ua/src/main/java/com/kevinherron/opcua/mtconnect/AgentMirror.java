package com.kevinherron.opcua.mtconnect;

import static com.kevinherron.opcua.mtconnect.Nodes.segment;

import com.kevinherron.mtconnect.AgentListener;
import com.kevinherron.mtconnect.Devices;
import com.kevinherron.mtconnect.MtConnectClient;
import com.kevinherron.mtconnect.Streams;
import java.io.IOException;
import java.math.BigInteger;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Serial model and observation updates. Slow or unsupported asset requests cannot stall /sample.
 */
final class AgentMirror implements AgentListener, AutoCloseable {
  private static final Logger logger = LoggerFactory.getLogger(AgentMirror.class);
  private final MtConnectClient client;
  private final String id;
  private final String path;
  private final Nodes nodes;
  private final AgentStatus status;
  private final ScheduledThreadPoolExecutor inventory;
  private final AtomicBoolean refresh = new AtomicBoolean();
  private DeviceGraph graph;
  private final AssetInventory assets;
  private Devices probe;
  private volatile boolean closed;
  private boolean disconnectedNotified;
  private volatile ConnectionState state = ConnectionState.CONNECTING;
  private volatile long generation;

  AgentMirror(
      InstanceSpace space,
      CompanionModel model,
      NodeId root,
      String id,
      MtConnectClient client,
      MtConnectBinding.AgentOptions options) {
    this.client = client;
    this.id = id;
    path = "agent/" + segment(id);
    nodes = new Nodes(space, model, options);
    var folder = nodes.folder(root, path, nodes.local(id));
    options
        .additionalParent()
        .ifPresent(parent -> nodes.link(parent, NodeIds.Organizes, folder.getNodeId()));
    status = new AgentStatus(nodes, folder);
    nodes.folder(folder.getNodeId(), path + "/assets", nodes.local("Assets"));
    nodes.install(null);

    assets = new AssetInventory(nodes, path);
    inventory =
        new ScheduledThreadPoolExecutor(
            1,
            task -> {
              var thread = new Thread(task, "mtconnect-assets-" + id);
              thread.setDaemon(true);
              return thread;
            });
    long initialDelayMs = ThreadLocalRandom.current().nextLong(30_000L, 45_000L);
    inventory.scheduleWithFixedDelay(
        this::loadAssets, initialDelayMs, 30_000L, TimeUnit.MILLISECONDS);
  }

  ConnectionState state() {
    return state;
  }

  @Override
  public synchronized void onModel(Devices devices) throws IOException {
    if (closed) {
      return;
    }
    generation++;
    try {
      boolean changed = probe == null || !probe.devices().equals(devices.devices());
      if (changed) {
        var replacement = new DeviceGraph(nodes.newGroup(), path, devices);
        replacement.install(graph);
        graph = replacement;
      }
      boolean assetsDisabled = Long.valueOf(0).equals(devices.header().assetBufferSize());
      if (changed
          || assetsDisabled
          || !probe.header().instanceId().equals(devices.header().instanceId())) {
        disconnectedNotified = false;
        assets.clear();
        if (assetsDisabled) {
          status.inventoryUpdated(0);
        } else {
          status.inventoryPending();
        }
      }
      probe = devices;
    } catch (RuntimeException e) {
      throw new IOException("Invalid probe for " + id, e);
    }
  }

  @Override
  public synchronized void onCurrent(Streams current) throws IOException {
    if (closed) {
      return;
    }
    apply(current, true);
    if (state != ConnectionState.CONNECTED) {
      logger.info(
          "MTConnect agent {} synchronized at sequence {}", id, current.header().nextSequence());
    }
    status.synchronizedWith(probe);
    state = ConnectionState.CONNECTED;
    disconnectedNotified = false;
    graph.resolveAssetTypes(assets);
    requestAssets();
  }

  @Override
  public synchronized void onSample(Streams sample) throws IOException {
    if (closed) {
      return;
    }
    if (apply(sample, false)) {
      graph.resolveAssetTypes(assets);
      requestAssets();
    }
  }

  private boolean apply(Streams streams, boolean snapshot) throws IOException {
    try {
      boolean sawAsset = graph.apply(streams, snapshot);
      status.received(streams);
      return sawAsset;
    } catch (RuntimeException e) {
      throw new IOException("Unable to apply observations for " + id, e);
    }
  }

  @Override
  public synchronized void onFailure(IOException failure) {
    if (closed) {
      return;
    }
    boolean transitioning = state != ConnectionState.DISCONNECTED;
    if (transitioning) {
      logger.warn("MTConnect agent {} disconnected: {}", id, summary(failure));
    }
    logger.debug("Synchronization failure for {}", id, failure);
    generation++;
    state = ConnectionState.DISCONNECTED;
    if (transitioning || !disconnectedNotified) {
      disconnectedNotified = true;
      status.disconnected();
      if (graph != null) {
        graph.disconnected();
      }
      assets.disconnected();
    }
  }

  // Keep multi-line agent responses and potentially very large XML errors out of warnings.
  private static String summary(Exception failure) {
    String description = failure.toString();
    if (description.length() > 512) {
      description = description.substring(0, 512) + "...";
    }
    return description.replace('\r', ' ').replace('\n', ' ');
  }

  private void requestAssets() {
    if (refresh.compareAndSet(false, true)) {
      inventory.execute(
          () -> {
            refresh.set(false);
            loadAssets();
          });
    }
  }

  private void loadAssets() {
    long expected;
    int count;
    BigInteger instanceId;
    synchronized (this) {
      if (closed || state != ConnectionState.CONNECTED) {
        return;
      }
      expected = generation;
      instanceId = probe.header().instanceId();
      Long size = probe.header().assetBufferSize();
      if (size != null && size == 0) {
        return;
      }
      count = (int) Math.min(100_000, size == null ? 1024 : size);
    }

    try {
      var response = client.assets(count);
      if (closed || generation != expected) {
        return;
      }
      if (!response.header().instanceId().equals(instanceId)) {
        throw new IOException("Asset inventory belongs to a different agent instance");
      }
      var prepared = assets.prepare(response, count);
      synchronized (this) {
        if (!closed && generation == expected) {
          assets.commit(prepared);
          status.inventoryUpdated(assets.size());
          graph.resolveAssetTypes(assets);
        }
      }
    } catch (IOException | RuntimeException e) {
      synchronized (this) {
        if (!closed && generation == expected) {
          assets.disconnected();
          status.inventoryUnavailable();
        }
      }
      if (e instanceof IOException) {
        logger.debug("Asset inventory unavailable for {}", id, e);
      } else {
        logger.warn("Invalid asset inventory for {}: {}", id, summary(e));
      }
    }
  }

  @Override
  public synchronized void close() {
    closed = true;
    state = ConnectionState.STOPPED;
    inventory.shutdownNow();
    assets.clear();
    if (graph != null) {
      graph.remove();
      graph = null;
    }
    nodes.remove();
    probe = null;
  }

  /** Stop background refresh and release in-memory state when the whole InstanceSpace closes. */
  synchronized void closeForShutdown() {
    closed = true;
    state = ConnectionState.STOPPED;
    inventory.shutdownNow();
    assets.release();
    if (graph != null) {
      graph.release();
      graph = null;
    }
    nodes.release();
    probe = null;
  }
}
