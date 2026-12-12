package com.kevinherron.opcua.mtconnect;

import com.kevinherron.mtconnect.AgentSubscription;
import com.kevinherron.mtconnect.MtConnectClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.Session;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.EventItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.slf4j.LoggerFactory;

/**
 * Installs the companion model and a read-only instance namespace in a Milo server. Start once,
 * before adding agents, either before or after server startup. Each agent synchronizes
 * independently. The embedder retains ownership of the server and clients.
 */
public final class MtConnectBinding implements AutoCloseable {
  public static final String NAMESPACE_URI = "urn:mtconnect:instances";
  private final OpcUaServer server;
  private final ScheduledExecutorService inventoryTimer;
  private final Map<String, Registration> agents = new ConcurrentHashMap<>();
  private MtConnectNamespace namespace;
  private volatile InstanceSpace space;
  private CompanionModel model;
  private volatile NodeId root;
  private volatile boolean closed;

  public MtConnectBinding(OpcUaServer server) {
    this(server, server.getScheduledExecutorService());
  }

  /** Borrow a scheduler for periodic inventory triggers. HTTP and parsing use the client. */
  public MtConnectBinding(OpcUaServer server, ScheduledExecutorService inventoryTimer) {
    this.server = Objects.requireNonNull(server);
    this.inventoryTimer = Objects.requireNonNull(inventoryTimer);
  }

  /** Load the companion model and create the MTConnectDevices folder under Objects. */
  public synchronized void startup() {
    if (closed || namespace != null) {
      throw new IllegalStateException("Binding already started or closed");
    }
    if (server.getAddressSpaceManager().getManagedNode(MtConnectNodeIds.MTDeviceType).isPresent()) {
      throw new IllegalStateException("MTConnect namespace already registered");
    }
    namespace = MtConnectNamespace.create(server);
    try {
      // AssetModel updates the ObjectType and VariableType trees once for both namespaces.
      namespace.attach(false);
      space = new InstanceSpace(server, inventoryTimer);
      space.startup();
      model = new CompanionModel(space, namespace);
      var nodes = new Nodes(space, model);
      var rootId =
          nodes
              .folder(NodeIds.ObjectsFolder, "devices", nodes.local("MTConnectDevices"))
              .getNodeId();
      nodes.install(null);
      root = rootId;
    } catch (RuntimeException | Error e) {
      try {
        close();
      } catch (RuntimeException cleanup) {
        e.addSuppressed(cleanup);
      }
      throw e;
    }
  }

  /**
   * Delegate the server-wide ConditionRefresh and ConditionRefresh2 methods to this binding. Use
   * only on a server where this binding owns all conditions, after startup and before adding
   * agents. Closing the binding restores the previous handlers.
   */
  public synchronized void installConditionRefresh() {
    if (closed || root == null || !agents.isEmpty()) {
      throw new IllegalStateException("Install refresh after startup and before adding agents");
    }
    space.refresh.install();
  }

  /** Start polling after Milo startup with a one-second interval when caught up. */
  public void addAgent(String id, MtConnectClient client) {
    addAgent(id, client, Duration.ofSeconds(1));
  }

  /**
   * Start a background reader and return before synchronization. The stable, case-sensitive ID is
   * part of each NodeId in this agent's subtree. The caller retains ownership of the client.
   */
  public void addAgent(String id, MtConnectClient client, Duration interval) {
    addAgent(id, client, interval, AgentOptions.DEFAULT);
  }

  /**
   * Host integration for one agent. The optional extra parent organizes the same agent folder. The
   * initializer runs before publication for every instance node, including rebuilt subtrees. The
   * event predicate receives a session for direct subscriptions or an empty Optional for
   * publication to the server-wide notifier, where individual recipients are unknown.
   */
  public record AgentOptions(
      Optional<NodeId> additionalParent,
      Consumer<UaNode> initialize,
      Predicate<Optional<Session>> allowEvents) {
    public static final AgentOptions DEFAULT = new AgentOptions(Optional.empty(), node -> {});

    public AgentOptions(Optional<NodeId> additionalParent, Consumer<UaNode> initialize) {
      this(additionalParent, initialize, session -> true);
    }

    public AgentOptions {
      Objects.requireNonNull(additionalParent);
      Objects.requireNonNull(initialize);
      Objects.requireNonNull(allowEvents);
    }
  }

  /** Start polling with host-specific browse, access and event settings. */
  public synchronized void addAgent(
      String id, MtConnectClient client, Duration interval, AgentOptions options) {
    ensureRunning();
    if (id.isBlank() || agents.containsKey(id)) {
      throw new IllegalArgumentException("Blank or duplicate agent ID: " + id);
    }
    Objects.requireNonNull(client);
    var agent = new AgentMirror(space, model, root, id, client, options);
    try {
      var subscription = client.follow(interval, agent);
      agents.put(id, new Registration(agent, subscription));
    } catch (RuntimeException e) {
      agent.close();
      throw e;
    }
  }

  /** The current synchronization state, or STOPPED when the agent is absent. */
  public ConnectionState connectionState(String id) {
    if (id == null) {
      return ConnectionState.STOPPED;
    }
    var registration = agents.get(id);
    return registration == null ? ConnectionState.STOPPED : registration.state();
  }

  /** Stop monitoring an agent and remove its instance nodes. */
  public synchronized void removeAgent(String id) {
    if (id == null) {
      return;
    }
    var registration = agents.remove(id);
    if (registration != null) {
      registration.close();
    }
  }

  private void ensureRunning() {
    if (closed || root == null) {
      throw new IllegalStateException("Binding is not running");
    }
  }

  /**
   * Recheck exception-based value items after a host-side change, such as updated permissions.
   * Periodic items already read in the session context on their next scheduled sample.
   */
  public void resampleZeroIntervalItems() {
    InstanceSpace current = space;
    if (closed || current == null || root == null) {
      throw new IllegalStateException("Binding is not running");
    }
    current.resampleZeroIntervalItems();
  }

  /**
   * Capture items that the host keeps alive across server replacement. Call after the old server
   * has deleted its sessions and before closing this binding. This does not migrate OPC UA sessions
   * or subscriptions.
   */
  public synchronized MonitoredItems monitoredItems() {
    ensureRunning();
    return new MonitoredItems(namespace.dataItems(), space.dataItems(), space.eventItems());
  }

  /**
   * Resume sampling surviving items on the new server. An item's ReadValueId includes the original
   * namespace index. If it changed, the host must recreate the item using the namespace URI.
   */
  public synchronized void restoreMonitoredItems(MonitoredItems items) {
    ensureRunning();
    namespace.onDataItemsCreated(matching(items.modelItems(), namespace.getNamespaceIndex()));
    space.onDataItemsCreated(matching(items.instanceItems(), space.getNamespaceIndex()));
    space.onEventItemsCreated(matching(items.eventItems(), space.getNamespaceIndex()));
  }

  private static <T extends MonitoredItem> List<T> matching(List<T> items, UShort index) {
    var matching =
        items.stream()
            .filter(item -> item.getReadValueId().getNodeId().getNamespaceIndex().equals(index))
            .toList();
    if (matching.size() != items.size()) {
      LoggerFactory.getLogger(MtConnectBinding.class)
          .warn(
              "Namespace index changed. Recreate {} monitored items in namespace {}",
              items.size() - matching.size(),
              index);
    }
    return matching;
  }

  /** A snapshot of the host's registrations in the model and instance namespaces. */
  public record MonitoredItems(
      List<DataItem> modelItems, List<DataItem> instanceItems, List<EventItem> eventItems) {
    public MonitoredItems {
      modelItems = List.copyOf(modelItems);
      instanceItems = List.copyOf(instanceItems);
      eventItems = List.copyOf(eventItems);
    }
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;

    var registered = List.copyOf(agents.values());
    agents.clear();
    var currentSpace = space;
    var currentNamespace = namespace;
    space = null;
    namespace = null;
    model = null;
    root = null;

    var cleanup = new ArrayList<Runnable>(registered.size() * 2 + 2);
    registered.forEach(registration -> cleanup.add(registration::closeSubscription));
    registered.forEach(registration -> cleanup.add(registration::closeMirrorForShutdown));
    if (currentSpace != null) {
      cleanup.add(currentSpace::shutdown);
    }
    if (currentNamespace != null) {
      cleanup.add(currentNamespace::detach);
    }

    RuntimeException failure = null;
    for (var action : cleanup) {
      try {
        action.run();
      } catch (RuntimeException e) {
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private record Registration(AgentMirror agent, AgentSubscription subscription) {
    ConnectionState state() {
      return agent.state();
    }

    void closeSubscription() {
      subscription.close();
    }

    void closeMirrorForShutdown() {
      agent.closeForShutdown();
    }

    void close() {
      try {
        subscription.close();
      } finally {
        agent.close();
      }
    }
  }
}
