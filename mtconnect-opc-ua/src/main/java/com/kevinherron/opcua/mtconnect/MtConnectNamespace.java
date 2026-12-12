package com.kevinherron.opcua.mtconnect;

import com.digitalpetri.opcua.uanodeset.namespace.NodeSetNamespace;
import com.kevinherron.opcua.mtconnect.model.DataTypeInitializer;
import com.kevinherron.opcua.mtconnect.model.server.ObjectTypeInitializer;
import com.kevinherron.opcua.mtconnect.model.server.VariableTypeInitializer;
import java.io.InputStream;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.jspecify.annotations.NullMarked;

/** Published OPC UA companion types. Use {@link MtConnectBinding} to add live agent instances. */
@NullMarked
public class MtConnectNamespace extends NodeSetNamespace {

  public static final String NAMESPACE_URI = "http://opcfoundation.org/UA/MTConnect/v2/";

  private final Set<DataItem> dataItems = ConcurrentHashMap.newKeySet();
  private boolean updateTypeTrees = true;

  private MtConnectNamespace(OpcUaServer server) {
    super(server, NAMESPACE_URI);

    // The NodeSet loader refreshes DataTypes and ReferenceTypes. A running server can also have
    // cached its object and variable hierarchies before we arrived.
    getLifecycleManager()
        .addStartupTask(
            () -> {
              if (updateTypeTrees) {
                server.updateObjectTypeTree();
                server.updateVariableTypeTree();
              }
            });
    getLifecycleManager().addShutdownTask(dataItems::clear);
  }

  List<DataItem> dataItems() {
    return List.copyOf(dataItems);
  }

  @Override
  public void onDataItemsCreated(List<DataItem> items) {
    dataItems.addAll(items);
    super.onDataItemsCreated(items);
  }

  @Override
  public void onDataItemsDeleted(List<DataItem> items) {
    items.forEach(dataItems::remove);
    super.onDataItemsDeleted(items);
  }

  void attach() {
    attach(true);
  }

  void attach(boolean updateTypeTrees) {
    this.updateTypeTrees = updateTypeTrees;
    // JAXB discovers its provider through the thread context loader. A host's lifecycle thread
    // need not have access to the libraries visible to this namespace.
    var thread = Thread.currentThread();
    var previous = thread.getContextClassLoader();
    try {
      thread.setContextClassLoader(MtConnectNamespace.class.getClassLoader());
      startup();
    } finally {
      thread.setContextClassLoader(previous);
    }
  }

  void detach() {
    if (getSubscriptionModel().isRunning()) {
      shutdown();
    } else {
      // The NodeSet failed to load after registration. Milo cannot shut down the unstarted
      // SubscriptionModel and would skip unregistering the fragment and node manager.
      getComposite().unregister(this);
      unregisterNodeManager(getNodeManager());
    }

    // A host may notify us of a replacement after it has already removed namespace zero.
    var server = getServer();
    if (server.getAddressSpaceManager().getManagedNode(NodeIds.BaseObjectType).isPresent()) {
      server.updateDataTypeTree();
      server.updateReferenceTypeTree();
      server.updateObjectTypeTree();
      server.updateVariableTypeTree();
    }
  }

  @Override
  protected EncodingContext getEncodingContext() {
    return getServer().getStaticEncodingContext();
  }

  @Override
  protected List<InputStream> getNodeSetInputStreams() {
    InputStream inputStream =
        MtConnectNamespace.class.getResourceAsStream("/Opc.Ua.MTConnect.NodeSet2.xml");
    if (inputStream == null) {
      throw new IllegalStateException("MTConnect NodeSet missing");
    }

    return List.of(inputStream);
  }

  /**
   * Register generated codecs and type constructors and return an unstarted namespace. The binding
   * loads the NodeSet when it starts this namespace.
   */
  public static MtConnectNamespace create(OpcUaServer server) {
    var namespace = new MtConnectNamespace(server);

    DataTypeInitializer.initialize(server.getNamespaceTable(), server.getStaticDataTypeManager());

    ObjectTypeInitializer.initialize(server.getNamespaceTable(), server.getObjectTypeManager());
    VariableTypeInitializer.initialize(server.getNamespaceTable(), server.getVariableTypeManager());

    return namespace;
  }
}
