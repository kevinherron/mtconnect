package com.kevinherron.ignition.mtconnect;

import static com.kevinherron.ignition.mtconnect.Gateway.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.junit.jupiter.api.Test;

class CommissioningIT extends GatewayTest {
  @Test
  void gatewayPublishesTheDriverFormAndItsDefaults() throws Exception {
    var module = gateway.module(DRIVER);
    assertEquals("MTConnect Driver", module.required("name").asText());
    assertEquals("Free", module.required("licenseState").asText());
    assertEquals(
        System.getProperty("mtconnect.module.version"),
        module.required("version").asText().split(" ")[0]);

    var type = gateway.api("GET", "/resources/type/" + DEVICE, null);
    var candidates =
        type.required("extensionPoints").findParents("typeId").stream()
            .filter(entry -> DRIVER.equals(entry.path("typeId").asText()))
            .toList();
    assertEquals(1, candidates.size());
    var driver = candidates.get(0);
    assertTrue(driver.required("canCreate").asBoolean());
    assertEquals("MTConnect Agent", driver.required("label").asText());
    assertEquals(
        JSON.readTree(
            """
        {"url":"http://localhost:5000/","interval":1000,"timeout":15000,"maxDocumentBytes":33554432}
        """),
        driver.required("defaultSettings"));
    for (String action : List.of("addComponent", "editComponent")) {
      var form = driver.required(action);
      assertEquals(DEVICE, form.required("resourceType").asText());
      assertEquals(DRIVER, form.required("extensionPointType").asText());
      assertEquals(
          "SECRET", form.at("/settingsSchema/properties/authorization/x-form/fieldType").asText());
      var required = new HashSet<String>();
      form.at("/settingsSchema/required").forEach(field -> required.add(field.asText()));
      assertEquals(Set.of("url", "interval", "timeout", "maxDocumentBytes"), required);
    }
  }

  @Test
  void rejectsInvalidConfigurationBeforeStartingADevice() throws Exception {
    var source = mill.machine("invalid");
    var resource = configuration("Invalid", source.url());
    var settings = resource.withObject("/config/settings");
    settings.put("interval", 0).put("timeout", -1).put("maxDocumentBytes", 0);
    var errors = gateway.invalid("POST", resource);
    assertEquals(
        Set.of("settings.interval", "settings.timeout", "settings.maxDocumentBytes"),
        Set.copyOf(errors.findValuesAsText("fieldName")),
        errors::toString);
    for (String url :
        List.of(
            "ftp://mill/",
            source.url() + "?query=value",
            source.url() + "#fragment",
            "http://sample:private@mill:5000/",
            "http://mill:0/",
            "not a URL")) {
      var problem = gateway.invalid("POST", configuration("Invalid", url));
      assertEquals(
          List.of("settings.url"), problem.findValuesAsText("fieldName"), problem::toString);
      assertFalse(problem.toString().contains("private"));
    }
    assertTrue(gateway.devices().isEmpty());
    assertEquals(0, source.requests("probe"));
    assertEquals(
        StatusCodes.Bad_NodeIdUnknown,
        ua.value(ua.id("agent/Invalid/property/Connected")).statusCode().value());
  }

  @Test
  void rejectedEditPreservesTheRunningDeviceAndItsSubscriptions() throws Exception {
    var source = mill.machine("running");
    gateway.create("Running", source.url());
    gateway.awaitStatus("Running", "Connected");
    var position = ua.id("agent/Running/device/mill-01/item/xpos");
    try (var watch = ua.watch(position, 0)) {
      watch.good(125.25);
      var original = gateway.device("Running");
      long probes = source.requests("probe");
      var edit = original.deepCopy();
      edit.withObject("/config/settings").put("url", "ftp://mill/").put("interval", 0);
      var errors = gateway.invalid("PUT", edit);
      assertEquals(
          Set.of("settings.url", "settings.interval"),
          Set.copyOf(errors.findValuesAsText("fieldName")),
          errors::toString);
      assertEquals(original.required("signature"), gateway.device("Running").required("signature"));
      source.position("98.5");
      var next = watch.next();
      assertTrue(next.statusCode().isGood(), next::toString);
      assertEquals(98.5, next.value().value());
      assertEquals(probes, source.requests("probe"), "Rejected edit restarted the follower");
    }
  }

  @Test
  void unresolvedReferenceDoesNotSendAnonymousRequestsAndCanBeRepaired() throws Exception {
    var source = mill.machine("reference");
    String header = "Bearer " + UUID.randomUUID();
    source.requireAuthorization(header);
    String file = "/usr/local/bin/ignition/data/authorization-" + UUID.randomUUID();
    gateway
        .container()
        .copyFileToContainer(org.testcontainers.images.builder.Transferable.of(header), file);
    var provider = JSON.createObjectNode().put("enabled", true).put("name", "MillHeaders");
    var profile = provider.putObject("config");
    profile.putObject("profile").put("type", "file");
    profile
        .putObject("settings")
        .putObject("files")
        .putObject("current")
        .put("filePath", file)
        .put("fileType", "CLEARTEXT");
    String type = "ignition/secret-provider";
    gateway.save("POST", type, provider);
    try {
      var config = configuration("Reference", source.httpsUrl());
      var reference = config.withObject("/config/settings").putObject("authorization");
      reference
          .put("type", "Referenced")
          .putObject("data")
          .put("providerName", "MillHeaders")
          .put("secretName", "retired");
      gateway.create(config);
      gateway.awaitStatus("Reference", "Error resolving authorization");
      assertEquals(0, source.requests("probe"));
      assertEquals(0, source.requests("unauthorized"));

      var edit = gateway.device("Reference");
      edit.withObject("/config/settings/authorization/data").put("secretName", "current");
      gateway.update(edit);
      gateway.awaitStatus("Reference", "Connected");
      assertEquals(125.25, ua.read(ua.id("agent/Reference/device/mill-01/item/xpos")));
      assertEquals(0, source.requests("unauthorized"));
      assertTrue(source.requests("authorized") >= 2);
      assertFalse(gateway.container().getLogs().contains(header));
    } finally {
      if (!gateway.devices().isEmpty()) gateway.delete("Reference");
      var signature =
          gateway
              .api("GET", "/resources/find/" + type + "/MillHeaders", null)
              .required("signature")
              .asText();
      var deleted = gateway.api("DELETE", "/resources/" + type + "/MillHeaders/" + signature, null);
      assertTrue(deleted.required("success").asBoolean(), deleted::toString);
      assertEquals(0, gateway.container().execInContainer("rm", "--", file).getExitCode());
    }
  }

  @Test
  void resolvesAnEmbeddedHeaderOnlyForHttpsAndPicksUpRotationOnEdit() throws Exception {
    var source = mill.machine("secure");
    String first = "Bearer " + UUID.randomUUID();
    source.requireAuthorization(first);
    var resource = configuration("Secure", source.url());
    var settings = resource.withObject("/config/settings");
    JsonNode secret = gateway.encrypt(first);
    settings.set("authorization", secret);
    var problem = gateway.invalid("POST", resource);
    assertEquals(List.of("settings.url"), problem.findValuesAsText("fieldName"), problem::toString);
    assertTrue(problem.toString().contains("HTTPS"));
    assertEquals(0, source.requests("probe"));

    settings.put("url", source.mismatchedHttpsUrl());
    gateway.create(resource);
    gateway.awaitStatus("Secure", "Disconnected");
    assertEquals(0, source.requests("probe"), "Header sent to a TLS identity with the wrong name");
    assertEquals(0, source.requests("authorized"));
    assertEquals(0, source.requests("unauthorized"));

    gateway.edit("Secure", source.httpsUrl());
    gateway.awaitStatus("Secure", "Connected");
    var position = ua.id("agent/Secure/device/mill-01/item/xpos");
    assertEquals(125.25, ua.read(position));
    eventually(
        () ->
            assertEquals(
                86d, ua.read(ua.id("agent/Secure/asset/EM-12/LifeCycle/ToolLife/MINUTES"))));
    assertEquals(0, source.requests("unauthorized"));

    String rotated = "Bearer " + UUID.randomUUID();
    source.requireAuthorization(rotated);
    gateway.awaitStatus("Secure", "Disconnected");
    assertTrue(source.requests("unauthorized") > 0);
    assertEquals(StatusCodes.Bad_NoCommunication, ua.value(position).statusCode().value());
    source.position("89.75");
    var updated = gateway.device("Secure");
    updated.withObject("/config/settings").set("authorization", gateway.encrypt(rotated));
    gateway.update(updated);
    gateway.awaitStatus("Secure", "Connected");
    assertEquals(89.75, ua.read(position));
    var saved = gateway.device("Secure");
    assertEquals("Embedded", saved.at("/config/settings/authorization/type").asText());
    String logs = gateway.container().getLogs();
    for (String header : List.of(first, rotated)) {
      assertFalse(saved.toString().contains(header));
      assertFalse(logs.contains(header), "Gateway logs contain plaintext Authorization");
    }
  }
}
