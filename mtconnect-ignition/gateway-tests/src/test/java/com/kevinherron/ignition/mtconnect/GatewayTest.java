package com.kevinherron.ignition.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.testcontainers.containers.Network;
import org.w3c.dom.Element;

/** One lab per Failsafe JVM. Every test gets new sessions, machines and device resources. */
@ExtendWith(GatewayTest.Fixture.class)
@ResourceLock("gateway")
@Timeout(180)
abstract class GatewayTest {
  Gateway gateway;
  Mill mill;
  Ua ua;

  static void eventually(Await.Check check) throws Exception {
    Await.until(Duration.ofSeconds(20), check);
  }

  void disconnect() throws Exception {
    ua.close();
    ua = null;
  }

  void replaceOpcUaServer() throws Exception {
    var before = ua.read(NodeIds.Server_ServerStatus_StartTime);
    disconnect();
    gateway.restartOpcUa(before);
    reconnect();
  }

  void reconnect() throws Exception {
    ua = Ua.connect(gateway);
  }

  void assertSynchronized(String agent, Mill.Machine source) throws Exception {
    var header = (Element) source.xml("current").getElementsByTagNameNS("*", "Header").item(0);
    long first = Long.parseLong(header.getAttribute("firstSequence"));
    long last = Long.parseLong(header.getAttribute("lastSequence"));
    long capacity = Long.parseLong(header.getAttribute("bufferSize"));
    assertTrue(last - first + 1 <= capacity, agent + " exceeded the native buffer");
    String base = "agent/" + agent + "/property/";
    eventually(
        () -> {
          assertEquals(true, ua.read(ua.id(base + "Connected")));
          assertEquals(
              ulong(header.getAttribute("instanceId")), ua.read(ua.id(base + "InstanceId")));
          assertEquals(
              ulong(header.getAttribute("nextSequence")), ua.read(ua.id(base + "NextSequence")));
        });
  }

  static final class Fixture implements BeforeEachCallback, AfterEachCallback {
    private static final ExtensionContext.Namespace SCOPE =
        ExtensionContext.Namespace.create(Fixture.class);

    @Override
    public void beforeEach(ExtensionContext context) throws Exception {
      var lab =
          context
              .getRoot()
              .getStore(SCOPE)
              .getOrComputeIfAbsent(Lab.class, unused -> new Lab(), Lab.class);
      lab.start();
      var test = (GatewayTest) context.getRequiredTestInstance();
      test.gateway = lab.gateway;
      test.mill = lab.mill;
      test.reconnect();
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
      var test = (GatewayTest) context.getRequiredTestInstance();
      if (test.gateway == null) return;
      try (var client = test.ua) {
        boolean failed = context.getExecutionException().isPresent();
        if (failed) test.gateway.captureLogs();
        test.mill.finishTest(failed);
        for (var device : test.gateway.devices()) {
          test.gateway.delete(device.required("name").asText());
        }
      }
    }
  }

  private static final class Lab implements ExtensionContext.Store.CloseableResource {
    private final Network network = Network.newNetwork();
    private Mill mill;
    private Gateway gateway;
    private Throwable startupFailure;

    void start() throws Exception {
      if (startupFailure != null)
        throw new IllegalStateException("Shared Gateway startup failed", startupFailure);
      if (gateway != null) return;
      try (var identity = new MillIdentity()) {
        identity.generate();
        mill = new Mill(network, identity.cert, identity.key);
        mill.start();
        gateway =
            Gateway.start(
                network.getId(),
                identity.trust,
                Path.of("target", "gateway.log"),
                Gateway.Installation.PRELOAD);
      } catch (Exception | Error failure) {
        startupFailure = failure;
        throw failure;
      }
    }

    @Override
    public void close() {
      try (network;
          var source = mill;
          var host = gateway) {}
    }
  }
}
