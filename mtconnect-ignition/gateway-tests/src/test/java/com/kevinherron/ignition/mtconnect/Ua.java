package com.kevinherron.ignition.mtconnect;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.junit.jupiter.api.Assertions.*;

import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Predicate;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.OpcUaClientConfig;
import org.eclipse.milo.opcua.sdk.client.identity.UsernameProvider;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.subscriptions.OpcUaSubscription;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.DefaultClientCertificateValidator;
import org.eclipse.milo.opcua.stack.core.security.MemoryCertificateQuarantine;
import org.eclipse.milo.opcua.stack.core.security.MemoryTrustListManager;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseDirection;
import org.eclipse.milo.opcua.stack.core.types.enumerated.BrowseResultMask;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.BrowseDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeFilter;
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.eclipse.milo.opcua.stack.core.util.CertificateUtil;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.core.util.validation.ValidationCheck;

/**
 * External Milo session. No driver, generated MTConnect classes or Ignition SDK on its classpath.
 */
final class Ua implements AutoCloseable {
  static final String INSTANCES = "urn:mtconnect:instances";
  static final String MODEL = "http://opcfoundation.org/UA/MTConnect/v2/";
  final OpcUaClient client;
  final int instances;
  final int companion;

  static Ua connect(Gateway gateway) throws Exception {
    return connect(gateway, SecurityPolicy.None);
  }

  static Ua connect(Gateway gateway, SecurityPolicy policy) throws Exception {
    var container = gateway.container();
    var endpoints = gateway.newChannel();
    var endpoint =
        endpoints.stream()
            .filter(e -> policy.getUri().equals(e.getSecurityPolicyUri()))
            .filter(e -> !e.getEndpointUrl().endsWith("/discovery"))
            .findFirst()
            .orElseThrow(() -> new AssertionError("No session endpoint for " + policy));
    var config =
        OpcUaClientConfig.builder()
            .setEndpoint(
                EndpointUtil.updateUrl(
                    endpoint, container.getHost(), container.getMappedOpcUaPort()))
            .setDiscoveryEndpoints(endpoints)
            .setRequestTimeout(uint(10_000));
    if (policy != SecurityPolicy.None) {
      assertEquals(MessageSecurityMode.SignAndEncrypt, endpoint.getSecurityMode());
      String uri = "urn:mtconnect:gateway:client";
      var keys = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
      var cert =
          new SelfSignedCertificateBuilder(keys)
              .setApplicationUri(uri)
              .setCommonName("MTConnect Gateway tests")
              .addIpAddress("127.0.0.1")
              .build();
      var trust = new MemoryTrustListManager();
      trust.addTrustedCertificate(
          CertificateUtil.decodeCertificate(gateway.trustClient(cert.getEncoded())));
      config
          .setApplicationUri(uri)
          .setKeyPair(keys)
          .setCertificate(cert)
          .setCertificateChain(new X509Certificate[] {cert})
          .setCertificateValidator(
              new DefaultClientCertificateValidator(
                  trust, ValidationCheck.ALL_OPTIONAL_CHECKS, new MemoryCertificateQuarantine()))
          .setIdentityProvider(
              new UsernameProvider(container.getUsername(), container.getPassword()));
    }
    var client = OpcUaClient.create(config.build());
    try {
      client.connect();
      return new Ua(client);
    } catch (UaException | RuntimeException | Error e) {
      client.disconnect();
      throw e;
    }
  }

  private Ua(OpcUaClient client) {
    this.client = client;
    instances = namespace(INSTANCES);
    companion = namespace(MODEL);
  }

  int namespace(String uri) {
    var index = client.getNamespaceTable().getIndex(uri);
    assertNotNull(index, uri);
    return index.intValue();
  }

  NodeId id(String path) {
    return new NodeId(instances, path);
  }

  NodeId model(int number) {
    return new NodeId(companion, number);
  }

  DataValue value(NodeId id) throws UaException {
    return client.readValue(0, TimestampsToReturn.Both, id);
  }

  Object read(NodeId id) throws UaException {
    var value = value(id);
    assertTrue(value.statusCode().isGood(), () -> id + " -> " + value);
    return value.value().value();
  }

  Object attribute(NodeId id, AttributeId attribute) throws UaException {
    var request = new ReadValueId(id, attribute.uid(), null, null);
    var value = client.read(0, TimestampsToReturn.Both, List.of(request)).getResults()[0];
    assertTrue(value.statusCode().isGood(), () -> id + " " + attribute + " -> " + value);
    return value.value().value();
  }

  EUInformation units(NodeId id) throws UaException {
    var units = assertInstanceOf(ExtensionObject.class, read(child(id, "EngineeringUnits")));
    return assertInstanceOf(EUInformation.class, units.decode(client.getStaticEncodingContext()));
  }

  void readOnly(NodeId id, Object candidate) throws UaException {
    for (var attr : List.of(AttributeId.AccessLevel, AttributeId.UserAccessLevel)) {
      assertEquals(
          1, assertInstanceOf(Number.class, attribute(id, attr)).intValue(), id + " " + attr);
    }
    var before = read(id);
    var result =
        client.writeValues(List.of(id), List.of(new DataValue(new Variant(candidate)))).get(0);
    assertTrue(
        result.value() == StatusCodes.Bad_NotWritable
            || result.value() == StatusCodes.Bad_UserAccessDenied,
        () -> id + " write -> " + result);
    assertEquals(before, read(id), id::toString);
  }

  List<ReferenceDescription> browse(NodeId id, NodeId type) throws UaException {
    var result =
        client.browse(
            new BrowseDescription(
                id,
                BrowseDirection.Forward,
                type,
                true,
                uint(0),
                uint(BrowseResultMask.All.getValue())));
    var refs = new ArrayList<ReferenceDescription>();
    while (true) {
      assertTrue(result.getStatusCode().isGood(), id + " -> " + result.getStatusCode());
      if (result.getReferences() != null) refs.addAll(Arrays.asList(result.getReferences()));
      var point = result.getContinuationPoint();
      if (point == null || point.isNullOrEmpty()) return refs;
      result = client.browseNext(false, List.of(point)).getResults()[0];
    }
  }

  NodeId child(NodeId start, String... names) throws UaException {
    var current = start;
    for (String name : names) {
      var refs = browse(current, NodeIds.HierarchicalReferences);
      var matches =
          refs.stream().filter(ref -> name.equals(ref.getBrowseName().getName())).toList();
      var parent = current;
      assertEquals(
          1,
          matches.size(),
          () ->
              "Expected one "
                  + name
                  + " under "
                  + parent
                  + ", saw "
                  + refs.stream().map(ReferenceDescription::getBrowseName).toList());
      current = matches.get(0).getNodeId().toNodeIdOrThrow(client.getNamespaceTable());
    }
    return current;
  }

  Watch watch(NodeId node, double samplingInterval) throws UaException {
    return watch(node, samplingInterval, null);
  }

  Watch watch(NodeId node, double samplingInterval, DataChangeFilter filter) throws UaException {
    return new Watch(node, samplingInterval, filter);
  }

  OpcUaSubscription subscribe(OpcUaMonitoredItem item) throws UaException {
    var subscription = new OpcUaSubscription(client, 100.0);
    subscription.create();
    try {
      subscription.addMonitoredItems(List.of(item));
      subscription.synchronizeMonitoredItems();
      assertEquals(StatusCode.GOOD, item.getCreateResult().orElseThrow(), item::toString);
      return subscription;
    } catch (UaException | RuntimeException | Error e) {
      subscription.delete();
      throw e;
    }
  }

  final class Watch implements AutoCloseable {
    private final LinkedBlockingQueue<DataValue> changes = new LinkedBlockingQueue<>();
    private final OpcUaSubscription subscription;
    private final NodeId node;
    final OpcUaMonitoredItem item;

    private Watch(NodeId node, double interval, DataChangeFilter filter) throws UaException {
      this.node = node;
      item = OpcUaMonitoredItem.newDataItem(node);
      item.setSamplingInterval(interval);
      if (filter != null) item.setFilter(filter);
      item.setQueueSize(uint(64));
      item.setDataValueListener((ignored, value) -> changes.add(value));
      subscription = subscribe(item);
    }

    void mode(MonitoringMode mode) {
      subscription.setMonitoringMode(mode, List.of(item));
      assertEquals(StatusCode.GOOD, item.getSetMonitoringModeResult().orElseThrow());
      assertEquals(mode, item.getMonitoringMode());
    }

    void interval(double millis) throws Exception {
      item.setSamplingInterval(millis);
      subscription.synchronizeMonitoredItems();
      assertEquals(StatusCode.GOOD, item.getModifyResult().orElseThrow());
      assertEquals(millis, item.getRevisedSamplingInterval().orElseThrow());
    }

    DataValue next() throws InterruptedException {
      return await(v -> true, "notification");
    }

    DataValue good(Object expected) throws InterruptedException {
      return await(
          v -> v.statusCode().isGood() && Objects.deepEquals(expected, v.value().value()),
          "Good " + expected);
    }

    DataValue bad(long code) throws InterruptedException {
      return await(v -> v.statusCode().value() == code, new StatusCode(code).toString());
    }

    DataValue await(Predicate<DataValue> check, String expected) throws InterruptedException {
      long deadline = System.nanoTime() + SECONDS.toNanos(20);
      DataValue last = null;
      while (System.nanoTime() < deadline) {
        var change = changes.poll(deadline - System.nanoTime(), NANOSECONDS);
        if (change == null) break;
        if (check.test(change)) return change;
        last = change;
      }
      throw new AssertionError(node + " expected " + expected + ", last notification: " + last);
    }

    @Override
    public void close() throws UaException {
      subscription.delete();
    }
  }

  @Override
  public void close() throws UaException {
    client.disconnect();
  }
}
