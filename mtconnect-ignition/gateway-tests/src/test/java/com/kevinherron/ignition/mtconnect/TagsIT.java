package com.kevinherron.ignition.mtconnect;

import static com.kevinherron.ignition.mtconnect.Gateway.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.junit.jupiter.api.Test;

/** The external client reads the tag provider. Ignition itself subscribes to the driver. */
class TagsIT extends GatewayTest {
  private static final String PROVIDER = "MtConnectTags";
  private static final String POSITION = "device/mill-01/item/xpos";
  private static final String TOOL = "asset/EM-12/LifeCycle/ToolLife/MINUTES";

  private NodeId periodic;
  private NodeId changes;
  private NodeId life;
  private NodeId connected;

  @Test
  void subscribedTagsFollowTheDeviceAcrossOutagesEditsAndRestarts() throws Exception {
    var machine = mill.machine("Tags");
    gateway.create("Tags", machine.url());
    gateway.awaitStatus("Tags", "Connected");
    eventually(() -> assertEquals(86.0, ua.read(ua.id("agent/Tags/" + TOOL))));

    try (var provider = createProvider()) {
      configureTags();
      browseTags();
      positions(125.25, machine.sourceTime());
      good(life, 86.0, machine.sourceTime());
      eventually(() -> assertEquals(true, ua.read(connected)));
      checkTagPermissions(machine);

      // Native UNAVAILABLE invalidates just the observation. Polling and inventory stay healthy.
      machine.position("UNAVAILABLE");
      bad(changes, StatusCode.BAD.value());
      assertEquals(true, ua.read(connected));
      assertEquals(86.0, ua.read(life));
      checkTimestampOnlyChange(machine, 123.5);

      machine.step("remove");
      // Exposed tags map a missing OPC item to generic Bad. The tag itself still exists.
      bad(life, StatusCode.BAD.value());
      eventually(() -> assertEquals(true, ua.read(connected)));
      machine.tool(72, 5);
      good(life, 72.0, machine.sourceTime());

      machine.step("offline");
      eventually(() -> assertEquals(false, ua.read(connected)));
      for (var tag : new NodeId[] {periodic, changes, life}) {
        bad(tag, StatusCodes.Bad_NoCommunication);
      }
      machine.position("88.5");
      machine.step("online");
      positions(88.5, machine.sourceTime());
      eventually(() -> assertEquals(72.0, ua.read(life)));
      eventually(() -> assertEquals(true, ua.read(connected)));

      var replacement = mill.machine("TagReplacement");
      replacement.position("31.25");
      gateway.edit("Tags", replacement.url());
      positions(31.25, replacement.sourceTime());
      eventually(() -> assertEquals(86.0, ua.read(life)));

      // Only reconnect our observer. Ignition owns the tag subscriptions and can recreate them.
      replaceOpcUaServer();
      browseTags();
      checkTimestampOnlyChange(replacement, 39.75);
      replacement.tool(52, 7);
      good(life, 52.0, replacement.sourceTime());
      eventually(() -> assertEquals(true, ua.read(connected)));

      // No tag reimport or device edits. A cold start must restore both tag groups and
      // subscriptions.
      disconnect();
      gateway.restart();
      reconnect();
      gateway.awaitStatus("Tags", "Connected");
      browseTags();
      checkTimestampOnlyChange(replacement, 41.5);
      replacement.tool(48, 8);
      good(life, 48.0, replacement.sourceTime());
      eventually(() -> assertEquals(true, ua.read(connected)));
    }
    bad(changes, StatusCodes.Bad_NodeIdUnknown);
  }

  private void checkTagPermissions(Mill.Machine machine) throws Exception {
    // The built-in connection is authenticated. Our anonymous observer can still read the device.
    try (var defaults = gateway.restrictDefaultReadAccessTo("Anonymous")) {
      for (var tag : new NodeId[] {periodic, changes, life, connected}) {
        bad(tag, StatusCodes.Bad_UserAccessDenied);
      }
      machine.position("107.5");
      eventually(() -> assertEquals(107.5, ua.read(ua.id("agent/Tags/" + POSITION))));
      bad(changes, StatusCodes.Bad_UserAccessDenied);
    }
    positions(107.5, machine.sourceTime());
    eventually(() -> assertEquals(86.0, ua.read(life)));
    eventually(() -> assertEquals(true, ua.read(connected)));
  }

  private AutoCloseable createProvider() throws Exception {
    var provider = JSON.createObjectNode().put("name", PROVIDER).put("enabled", true);
    var config = provider.putObject("config");
    config.putObject("profile").put("type", "STANDARD");
    config.putObject("settings").put("valuePersistence", "Database");
    gateway.save("POST", "ignition/tag-provider", provider);
    return () -> {
      var signature =
          gateway
              .api("GET", "/resources/find/ignition/tag-provider/" + PROVIDER, null)
              .required("signature")
              .asText();
      var result =
          gateway.api(
              "DELETE",
              "/resources/ignition/tag-provider/" + PROVIDER + "/" + signature + "?confirm=true",
              null);
      assertTrue(result.required("success").asBoolean(), result::toString);
    };
  }

  private void configureTags() throws Exception {
    eventually(
        () -> {
          var health =
              gateway
                  .api("GET", "/resources/find/ignition/tag-provider/" + PROVIDER, null)
                  .at("/healthchecks/status/result");
          assertTrue(health.path("healthy").asBoolean(), health::toString);
        });
    // 8.3.11 exposes tag import but no tag-group API. Use the provider's generated descriptor.
    var group =
        gateway
            .container()
            .execInContainer(
                "sh",
                "-ec",
                """
                cd data/config/resources/core/ignition/tag-group/%s
                mkdir Changes
                cat >Changes/config.json <<'JSON'
                {"config":{
                  "mode":"Direct", "rate":200, "opcDataMode":"Subscribed",
                  "opcua.samplingIntervalMS":0.0, "opcua.publishingIntervalMS":100.0,
                  "opcua.queueSize":10, "opcua.includeTimestampOnlyChanges":true
                }}
                JSON
                cp Default/resource.json Changes/resource.json
                """
                    .formatted(PROVIDER));
    assertEquals(0, group.getExitCode(), group::toString);
    gateway.api("POST", "/scan/config", null);
    eventually(
        () ->
            assertFalse(
                gateway.api("GET", "/scan/config", null).required("scanActive").asBoolean()));

    var config = JSON.createObjectNode();
    var tags = config.putArray("tags");
    tags.add(tag("Periodic", "Default", "Float8", POSITION));
    tags.add(tag("ByChange", "Changes", "Float8", POSITION).put("deadbandMode", "Off"));
    tags.add(tag("Life", "Changes", "Float8", TOOL));
    tags.add(tag("Connected", "Changes", "Boolean", "property/Connected"));
    var imported =
        gateway.api(
            "POST",
            "/tags/import?provider=" + PROVIDER + "&type=json&collisionPolicy=Abort",
            config);
    assertEquals(0, imported.required("failureCount").asInt(), imported::toString);
    assertEquals(tags.size(), imported.required("successCount").asInt(), imported::toString);
  }

  private static ObjectNode tag(String name, String group, String type, String path) {
    return JSON.createObjectNode()
        .put("name", name)
        .put("tagGroup", group)
        .put("tagType", "AtomicTag")
        .put("valueSource", "opc")
        .put("dataType", type)
        .put("opcServer", "Ignition OPC UA Server")
        .put("opcItemPath", "nsu=urn:mtconnect:instances;s=agent/Tags/" + path);
  }

  private void browseTags() throws Exception {
    eventually(
        () -> {
          var provider = ua.child(NodeIds.ObjectsFolder, "Tag Providers", PROVIDER);
          periodic = ua.child(provider, "Periodic");
          changes = ua.child(provider, "ByChange");
          life = ua.child(provider, "Life");
          connected = ua.child(provider, "Connected");
        });
  }

  private void checkTimestampOnlyChange(Mill.Machine machine, double position) throws Exception {
    machine.position(Double.toString(position));
    var firstTime = machine.sourceTime();
    positions(position, firstTime);
    // Same value, later native timestamp. Only the Changes group requests these reports.
    machine.position(Double.toString(position));
    assertTrue(machine.sourceTime().isAfter(firstTime));
    good(changes, position, machine.sourceTime());
  }

  private void positions(double expected, Instant sourceTime) throws Exception {
    good(periodic, expected, sourceTime);
    good(changes, expected, sourceTime);
  }

  private void good(NodeId tag, double expected, Instant sourceTime) throws Exception {
    eventually(
        () -> {
          var value = ua.value(tag);
          assertEquals(StatusCode.GOOD, value.statusCode(), () -> tag + " " + value);
          assertEquals(expected, value.value().value(), tag::toString);
          assertEquals(new DateTime(sourceTime), value.sourceTime(), tag::toString);
        });
  }

  private void bad(NodeId tag, long code) throws Exception {
    eventually(() -> assertEquals(new StatusCode(code), ua.value(tag).statusCode(), tag::toString));
  }
}
