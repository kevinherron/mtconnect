package com.kevinherron.ignition.mtconnect;

import static java.net.http.HttpResponse.BodyHandlers.ofByteArray;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.testcontainers.utility.MountableFile.forClasspathResource;
import static org.testcontainers.utility.MountableFile.forHostPath;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import javax.xml.parsers.DocumentBuilderFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.w3c.dom.Document;

/** Test control and native XML use a random loopback port. Ignition uses the private network. */
final class Mill implements AutoCloseable {
  // Same image as the comprehensive interop adapter.
  private static final String IMAGE =
      "python:3.13-alpine@sha256:758d04216452bb905dc25d2c34792b88c111eb4306b754a4cabb655293fca8a5";
  private static final ObjectMapper JSON = new ObjectMapper();
  private final HttpClient http = HttpClient.newHttpClient();
  private final GenericContainer<?> container;
  private final ArrayDeque<String> recent = new ArrayDeque<>();

  Mill(Network network, Path cert, Path key) {
    var fixture = Path.of("../../interop/mill");
    var binding = new PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(5000));
    container =
        new GenericContainer<>(IMAGE)
            .withNetwork(network)
            .withNetworkAliases("mill", "other-mill")
            .withExposedPorts(5000)
            .withCreateContainerCmdModifier(
                cmd -> {
                  cmd.withUser("65534:65534");
                  cmd.getHostConfig().withPublishAllPorts(false).withPortBindings(binding);
                })
            .withCopyFileToContainer(forHostPath(cert, 0444), "/mill.crt")
            .withCopyFileToContainer(forHostPath(key, 0444), "/mill.key")
            .withCopyFileToContainer(forHostPath(fixture.resolve("agent.py")), "/agent.py")
            .withCopyFileToContainer(forHostPath(fixture.resolve("mill.xml")), "/mill.xml")
            .withCopyFileToContainer(forHostPath(fixture.resolve("tool.xml")), "/tool.xml")
            .withCopyFileToContainer(forClasspathResource("mill_server.py"), "/mill_server.py")
            .withCommand("python", "-Bu", "/mill_server.py")
            .waitingFor(Wait.forHttp("/health"));
  }

  void start() {
    container.start();
  }

  @Override
  public void close() {
    container.close();
  }

  Machine machine(String name) throws Exception {
    var machine = new Machine(name);
    machine.step("create");
    return machine;
  }

  void finishTest(boolean failed) {
    if (failed) {
      System.err.println("Last mill commands and native request counts:");
      recent.forEach(System.err::println);
      if (container.getContainerId() != null) System.err.println(container.getLogs());
    }
    recent.clear();
  }

  /** Each path has its own model, history, request counters and transport faults. */
  final class Machine {
    private final String path;
    private JsonNode state;

    private Machine(String name) {
      path = "/" + URLEncoder.encode(name, UTF_8).replace("+", "%20") + "/";
    }

    String url() {
      return "http://mill:5000" + path;
    }

    String httpsUrl() {
      return "https://mill:5443" + path;
    }

    String mismatchedHttpsUrl() {
      // The same server and trusted certificate, but this alias is absent from its SAN.
      return "https://other-mill:5443" + path;
    }

    String nativeUrl() {
      return "http://" + container.getHost() + ":" + container.getMappedPort(5000) + path;
    }

    private byte[] send(HttpRequest.Builder request) throws Exception {
      var response = http.send(request.timeout(Duration.ofSeconds(5)).build(), ofByteArray());
      assertEquals(
          200, response.statusCode(), () -> response + ": " + new String(response.body(), UTF_8));
      return response.body();
    }

    Document xml(String operation) throws Exception {
      var bytes = send(HttpRequest.newBuilder(URI.create(nativeUrl() + operation)).GET());
      var xml = DocumentBuilderFactory.newDefaultNSInstance();
      xml.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      return xml.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
    }

    private void command(JsonNode command) throws Exception {
      var request =
          HttpRequest.newBuilder(URI.create(nativeUrl()))
              .header("X-Fixture", "mill")
              .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(command)));
      state = JSON.readTree(send(request));
      // Keep a short, per-test trace. Command arguments can include an Authorization header.
      String action = command.required("action").asText();
      if (!"state".equals(action)) {
        if (recent.size() == 20) recent.removeFirst();
        String label = command.path("fault").asText(action);
        recent.add(Instant.now() + " " + path + " " + label + " " + state);
      }
    }

    void step(String action) throws Exception {
      command(JSON.createObjectNode().put("action", action));
    }

    void position(String text) throws Exception {
      position("x", text);
    }

    void position(String axis, String text) throws Exception {
      command(
          JSON.createObjectNode().put("action", "position").put("axis", axis).put("value", text));
    }

    void series(String points) throws Exception {
      command(JSON.createObjectNode().put("action", "points").put("value", points));
    }

    void available(boolean available) throws Exception {
      command(
          JSON.createObjectNode()
              .put("action", "availability")
              .put("value", available ? "AVAILABLE" : "UNAVAILABLE"));
    }

    void condition(String level, String code, String text) throws Exception {
      command(
          JSON.createObjectNode()
              .put("action", "condition")
              .put("level", level)
              .put("code", code)
              .put("text", text));
    }

    void inject(String fault, String newPosition) throws Exception {
      command(
          JSON.createObjectNode()
              .put("action", "inject")
              .put("fault", fault)
              .put("value", newPosition));
    }

    void tool(int minutes, int parts) throws Exception {
      command(
          JSON.createObjectNode()
              .put("action", "tool")
              .put("minutes", minutes)
              .put("parts", parts));
    }

    void requireAuthorization(String value) throws Exception {
      command(JSON.createObjectNode().put("action", "authorize").put("header", value));
    }

    /** Count native GETs before using xml(), which also contributes to these totals. */
    long requests(String operation) throws Exception {
      step("state");
      return state.required("requests").path(operation).asLong();
    }

    long instance() {
      return state.required("instance").asLong();
    }

    long sequence() {
      return state.required("nextSequence").asLong();
    }

    Instant sourceTime() {
      return Instant.parse(state.required("timestamp").asText());
    }
  }
}
