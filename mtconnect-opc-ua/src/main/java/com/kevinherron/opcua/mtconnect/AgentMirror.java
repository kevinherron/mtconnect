package com.kevinherron.opcua.mtconnect;

import static com.kevinherron.opcua.mtconnect.Nodes.segment;

import com.kevinherron.mtconnect.AgentListener;
import com.kevinherron.mtconnect.AgentSubscription;
import com.kevinherron.mtconnect.Assets;
import com.kevinherron.mtconnect.Devices;
import com.kevinherron.mtconnect.MtConnectClient;
import com.kevinherron.mtconnect.PollingService;
import com.kevinherron.mtconnect.Streams;
import java.io.IOException;
import java.math.BigInteger;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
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
  private volatile InventoryRefresh refresh;
  private DeviceGraph graph;
  private final AssetInventory assets;
  private Devices probe;
  private volatile boolean closed;
  private boolean disconnectedNotified;
  private volatile ConnectionState state = ConnectionState.CONNECTING;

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
  }

  ConnectionState state() {
    return state;
  }

  @Override
  public synchronized void onModel(Devices devices) throws IOException {
    if (closed) {
      return;
    }
    stopRefresh();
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
    state = ConnectionState.DISCONNECTED;
    stopRefresh();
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
    if (refresh == null) {
      Long size = probe.header().assetBufferSize();
      if (size != null && size == 0) return;
      int count = (int) Math.min(100_000, size == null ? 1024 : size);
      refresh = new InventoryRefresh(probe.header().instanceId(), count);
    }
    refresh.request();
  }

  private void stopRefresh() {
    InventoryRefresh previous = refresh;
    refresh = null;
    if (previous != null) previous.cancel();
  }

  // Each synchronization gets its own request and coalescing state. The periodic trigger
  // never takes the mirror lock. Only processing workers prepare and commit inventory.
  private final class InventoryRefresh {
    private final BigInteger instanceId;
    private final int count;
    private final ScheduledFuture<?> periodic;
    private AgentSubscription pending;
    private boolean requested;

    InventoryRefresh(BigInteger instanceId, int count) {
      this.instanceId = instanceId;
      this.count = count;
      long delay = ThreadLocalRandom.current().nextLong(30_000L, 45_000L);
      periodic =
          nodes.space.inventory.scheduleWithFixedDelay(
              this::request, delay, 30_000L, TimeUnit.MILLISECONDS);
    }

    synchronized void request() {
      if (refresh != this) return;
      if (pending != null) {
        requested = true;
        return;
      }
      requested = false;
      pending = client.assetsAsync(count, this::complete);
    }

    synchronized void cancel() {
      PollingService.cancelTimer(nodes.space.inventory, periodic);
      if (pending != null) pending.close();
    }

    private void complete(Assets response, IOException error) {
      try {
        if (refresh != this) return;
        if (error != null) throw error;
        if (!response.header().instanceId().equals(instanceId)) {
          throw new IOException("Asset inventory belongs to a different agent instance");
        }
        var prepared = assets.prepare(response, count);
        synchronized (AgentMirror.this) {
          if (refresh != this) return;
          assets.commit(prepared);
          status.inventoryUpdated(assets.size());
          graph.resolveAssetTypes(assets);
        }
      } catch (IOException | RuntimeException e) {
        synchronized (AgentMirror.this) {
          if (refresh != this) return;
          assets.disconnected();
          status.inventoryUnavailable();
        }
        if (e instanceof IOException) {
          logger.debug("Asset inventory unavailable for {}", id, e);
        } else {
          logger.warn("Invalid asset inventory for {}: {}", id, summary(e));
        }
      } finally {
        synchronized (this) {
          pending = null;
          if (requested) request();
        }
      }
    }
  }

  @Override
  public synchronized void close() {
    closed = true;
    state = ConnectionState.STOPPED;
    stopRefresh();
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
    stopRefresh();
    assets.release();
    if (graph != null) {
      graph.release();
      graph = null;
    }
    nodes.release();
    probe = null;
  }
}
