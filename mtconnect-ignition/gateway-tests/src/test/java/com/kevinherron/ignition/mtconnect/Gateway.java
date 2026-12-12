package com.kevinherron.ignition.mtconnect;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mussonindustrial.testcontainers.ignition.IgnitionContainer;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.DiscoveryClient;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;

/** A disposable Gateway. This client can address only the container it commissioned. */
final class Gateway implements AutoCloseable {
  enum Installation {
    PRELOAD,
    PRELOAD_WITH_HOST_ACCESS,
    UPLOAD
  }

  static final String DRIVER = "com.kevinherron.mtconnect-driver";
  static final String OPC = "com.inductiveautomation.opcua";
  static final String DEVICE = OPC + "/device";
  static final ObjectMapper JSON = new ObjectMapper();

  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final IgnitionContainer container;
  private final String token;
  private final Path log;
  private List<EndpointDescription> endpoints;
  private long nextChannel = System.nanoTime();

  // Milo accepts four new channels per second from one remote address, including discovery.
  // Share discovery results and pace new sessions, including very short tests and restart probes.
  synchronized List<EndpointDescription> newChannel() throws Exception {
    if (endpoints == null) {
      pace();
      endpoints =
          DiscoveryClient.getEndpoints(container.getOpcUaDiscoveryUrl()).get(10, TimeUnit.SECONDS);
    }
    pace();
    return endpoints;
  }

  private void pace() throws InterruptedException {
    TimeUnit.NANOSECONDS.sleep(nextChannel - System.nanoTime());
    nextChannel = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300);
  }

  static Gateway start(String network, Path trustStore, Path log, Installation installation)
      throws Exception {
    var gateway = new Gateway(network, trustStore, log, installation);
    try {
      gateway.container.start();
      if (installation == Installation.UPLOAD) gateway.installNewDriver();
      else gateway.assertRunning();
      return gateway;
    } catch (Exception | Error failure) {
      gateway.close();
      throw failure;
    }
  }

  private Gateway(String network, Path trustStore, Path log, Installation installation)
      throws Exception {
    container = Provisioning.container(network, trustStore, installation);
    token = Provisioning.apiKey(container);
    this.log = log;
  }

  private void assertRunning() throws Exception {
    JsonNode info = api("GET", "/gateway-info", null);
    String version = info.required("ignitionVersion").asText();
    assertEquals(Provisioning.VERSION, version.split(" ")[0]);
    assertTrue(info.required("allowUnsignedModules").asBoolean());
    assertEquals("ACTIVE", module(OPC).required("state").asText());
    var driver = module(DRIVER);
    assertEquals("ACTIVE", driver.required("state").asText(), driver::toString);
    System.out.printf(
        "Ignition %s, driver %s, logs %s%n", version, driver.get("version"), log.toAbsolutePath());
  }

  IgnitionContainer container() {
    return container;
  }

  String endpoint() {
    return container.getOpcUaUrl();
  }

  JsonNode module(String id) throws Exception {
    var modules = api("GET", "/modules/healthy", null).required("items");
    for (var module : modules) {
      if (id.equals(module.required("id").asText())) return module;
    }
    throw new AssertionError("Module missing from /modules/healthy: " + id);
  }

  private HttpResponse<String> send(String method, String path, String contentType, String body)
      throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create(container.getGatewayUrl() + "/data/api/v1" + path))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", contentType)
            .header("X-Ignition-API-Token", token)
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body))
            .build();
    return http.send(request, HttpResponse.BodyHandlers.ofString());
  }

  JsonNode api(String method, String path, JsonNode body) throws Exception {
    var response = send(method, path, "application/json", body == null ? null : body.toString());
    assertTrue(response.statusCode() / 100 == 2, () -> response + " " + response.body());
    return JSON.readTree(response.body());
  }

  /** Trust only the generated client and return this Gateway's certificate for mutual trust. */
  byte[] trustClient(byte[] certificate) throws Exception {
    var base = container.getGatewayUrl() + "/data/opc-ua/api/v1/server";
    var upload =
        HttpRequest.newBuilder(URI.create(base + "/pki/certificates/trusted"))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/octet-stream")
            .header("X-Ignition-API-Token", token)
            .POST(HttpRequest.BodyPublishers.ofByteArray(certificate))
            .build();
    var response = http.send(upload, HttpResponse.BodyHandlers.ofString());
    assertTrue(response.statusCode() / 100 == 2, () -> response + " " + response.body());
    var download =
        HttpRequest.newBuilder(URI.create(base + "/certificate/download"))
            .timeout(Duration.ofSeconds(15))
            .header("X-Ignition-API-Token", token)
            .build();
    var server = http.send(download, HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(200, server.statusCode());
    return server.body();
  }

  JsonNode encrypt(String header) throws Exception {
    var response = send("POST", "/encryption/encrypt", "text/plain", header);
    assertEquals(200, response.statusCode());
    return JSON.createObjectNode()
        .put("type", "Embedded")
        .set("data", JSON.readTree(response.body()));
  }

  JsonNode invalid(String method, ObjectNode config) throws Exception {
    var response =
        send(
            method,
            "/resources/" + DEVICE,
            "application/json",
            JSON.createArrayNode().add(config).toString());
    assertEquals(422, response.statusCode(), response::body);
    return JSON.readTree(response.body()).required("fieldMessages");
  }

  static ObjectNode configuration(String name, String url) {
    var resource =
        JSON.createObjectNode().put("name", name).put("collection", "core").put("enabled", true);
    var config = resource.putObject("config");
    config
        .putObject("profile")
        .put("type", DRIVER)
        .put("browsePath", "")
        .putArray("rolePermissionMappings");
    config
        .putObject("settings")
        .put("url", url)
        .put("interval", 100)
        .put("timeout", 2000)
        .put("maxDocumentBytes", 1 << 20);
    return resource;
  }

  void create(String name, String url) throws Exception {
    create(configuration(name, url));
  }

  void create(String name, String url, int interval, int timeout, int limit) throws Exception {
    var resource = configuration(name, url);
    resource
        .withObject("/config/settings")
        .put("interval", interval)
        .put("timeout", timeout)
        .put("maxDocumentBytes", limit);
    create(resource);
  }

  void create(ObjectNode resource) throws Exception {
    save("POST", DEVICE, resource);
  }

  void edit(String name, String url) throws Exception {
    var device = device(name);
    device.withObject("/config/settings").put("url", url);
    update(device);
  }

  void update(ObjectNode device) throws Exception {
    save("PUT", DEVICE, device);
  }

  private static String encode(String name) {
    return URLEncoder.encode(name, UTF_8).replace("+", "%20");
  }

  ObjectNode device(String name) throws Exception {
    return (ObjectNode) api("GET", "/resources/find/" + DEVICE + "/" + encode(name), null);
  }

  JsonNode devices() throws Exception {
    return api("GET", "/resources/list/" + DEVICE, null).required("items");
  }

  void delete(String name) throws Exception {
    String signature = device(name).required("signature").asText();
    var result = api("DELETE", "/resources/" + DEVICE + "/" + encode(name) + "/" + signature, null);
    assertTrue(result.required("success").asBoolean(), result::toString);
  }

  void rename(String name, String newName) throws Exception {
    var result =
        api(
            "POST",
            "/resources/rename/" + DEVICE + "/" + encode(name),
            JSON.createObjectNode().put("name", newName).put("references", "UPDATE"));
    assertTrue(result.required("success").asBoolean(), result::toString);
  }

  void awaitStatus(String name, String expected) throws Exception {
    Await.until(
        Duration.ofSeconds(30),
        () -> {
          var status = device(name).at("/healthchecks/status/result");
          assertEquals(expected, status.path("message").asText(), () -> name + " " + status);
          assertEquals(
              "Connected".equals(expected),
              status.required("healthy").asBoolean(),
              status::toString);
        });
  }

  ObjectNode singleton(String type) throws Exception {
    return (ObjectNode) api("GET", "/resources/singleton/" + OPC + "/" + type, null);
  }

  static ArrayNode grant(String role) {
    var grant = JSON.createArrayNode();
    grant.addObject().put("role", role).putArray("permissions").add("Browse").add("Read");
    return grant;
  }

  AutoCloseable restrictDefaultReadAccessTo(String role) throws Exception {
    var access = singleton("access-control");
    String key = "defaultDeviceRolePermissionMappings";
    var initial = access.required("config").required(key);
    access.withObject("/config").set(key, grant(role));
    save("PUT", OPC + "/access-control", access);
    return () -> {
      var current = singleton("access-control");
      current.withObject("/config").set(key, initial);
      save("PUT", OPC + "/access-control", current);
    };
  }

  void save(String method, String type, JsonNode resource) throws Exception {
    var result = api(method, "/resources/" + type, JSON.createArrayNode().add(resource));
    assertTrue(result.required("success").asBoolean(), result::toString);
  }

  void awaitWorkers(String... names) throws Exception {
    var expected = new ArrayList<String>();
    for (String name : names) {
      expected.add("mtconnect-follow");
      expected.add("mtconnect-assets-" + name);
    }
    expected.sort(null);
    Await.until(
        Duration.ofSeconds(15),
        () -> {
          var threads =
              api("GET", "/diagnostics/threads/threaddump?search=mtconnect&limit=100", null)
                  .required("items");
          var workers = new ArrayList<String>();
          for (var thread : threads) {
            var name = thread.required("name").asText();
            if (name.equals("mtconnect-follow") || name.startsWith("mtconnect-assets-"))
              workers.add(name);
          }
          workers.sort(null);
          assertEquals(expected, workers, "Gateway polling and inventory workers");
        });
    var report = api("GET", "/diagnostics/threads/deadlocks", null);
    // 8.3.11 omits the empty array and returns {} when no deadlocks are reported.
    assertTrue(report.isObject(), report::toString);
    if (!report.isEmpty()) {
      var deadlocks = report.required("deadlocks");
      assertTrue(deadlocks.isArray() && deadlocks.isEmpty(), report::toString);
    }
  }

  /** A change to the module's server configuration replaces Milo without restarting the Gateway. */
  void restartOpcUa(Object before) throws Exception {
    var settings = singleton("server-config");
    var advanced = settings.withObject("/config/advanced");
    advanced.put(
        "maxSessionCount", advanced.required("maxSessionCount").intValue() == 100 ? 101 : 100);
    if ("external".equals(settings.required("collection").asText())) {
      var override = JSON.createObjectNode().put("collection", "core").put("enabled", true);
      override.set("config", settings.required("config"));
      save("POST", OPC + "/server-config", override);
    } else {
      save("PUT", OPC + "/server-config", settings);
    }
    Await.until(
        Duration.ofSeconds(60),
        () -> {
          try (var client = Ua.connect(this)) {
            assertNotEquals(before, client.read(NodeIds.Server_ServerStatus_StartTime));
          } catch (UaException e) {
            throw new AssertionError("Waiting for replacement OPC UA server", e);
          }
        });
  }

  private void installNewDriver() throws Exception {
    var opcBefore = module(OPC).required("startupTime");
    for (var module : api("GET", "/modules/healthy", null).required("items")) {
      assertNotEquals(DRIVER, module.required("id").asText());
    }
    uploadAndInstall();
    restartGateway(opcBefore);
  }

  void reinstall() throws Exception {
    long before = completedUpgrades();
    uploadAndInstall();
    restart();
    // The healthy-modules API keeps shouldUpgrade=false for an identical version.
    // Require evidence that this restart applied the archive we just uploaded.
    assertEquals(before + 1, completedUpgrades(), "Expected module upgrade in " + log);
  }

  private long completedUpgrades() {
    String marker = "Finalizing upgrade of module '" + DRIVER + "'";
    return container.getLogs().lines().filter(line -> line.contains(marker)).count();
  }

  private void uploadAndInstall() throws Exception {
    var url =
        container.getGatewayUrl()
            + "/data/api/v1/modules/upload?fileName="
            + Provisioning.MODULE.getFileName();
    var upload =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/octet-stream")
            .header("X-Ignition-API-Token", token)
            .POST(HttpRequest.BodyPublishers.ofFile(Provisioning.MODULE))
            .build();
    var response = http.send(upload, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response::body);
    var info = JSON.readTree(response.body());
    assertEquals(DRIVER, info.required("moduleId").asText());
    assertTrue(info.required("licenseAccepted").asBoolean());
    assertFalse(info.required("containsCert").asBoolean(), info::toString);
    if (!info.required("certAccepted").asBoolean()) {
      var accepted = api("POST", "/modules/certificate?moduleId=" + DRIVER, null);
      assertTrue(accepted.required("success").asBoolean(), accepted::toString);
    }
    var result = api("POST", "/modules/install?moduleId=" + DRIVER, null);
    assertTrue(result.required("success").asBoolean(), result::toString);
  }

  void restart() throws Exception {
    var before = module(DRIVER).required("startupTime");
    restartGateway(module(OPC).required("startupTime"));
    assertNotEquals(before, module(DRIVER).required("startupTime"));
  }

  private void restartGateway(JsonNode opcBefore) throws Exception {
    var result = container.execInContainer("timeout", "120", "./gwcmd.sh", "--restart", "-y");
    assertEquals(0, result.getExitCode(), result::toString);
    endpoints = null;
    assertRunning();
    assertNotEquals(opcBefore, module(OPC).required("startupTime"));
    assertFalse(module(DRIVER).required("shouldUpgrade").asBoolean());
  }

  void captureLogs() {
    if (container.getContainerId() == null) return;
    try {
      Files.writeString(log, container.getLogs());
    } catch (IOException | RuntimeException e) {
      System.err.println("Failed saving " + log + ": " + e);
    }
  }

  @Override
  public void close() {
    captureLogs();
    container.close();
  }
}
