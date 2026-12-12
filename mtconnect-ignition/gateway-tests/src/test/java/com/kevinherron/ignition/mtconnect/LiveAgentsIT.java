package com.kevinherron.ignition.mtconnect;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Install by upload to a commissioned Gateway, then compare three live upstream implementations.
 */
@Tag("live")
class LiveAgentsIT {
  @Test
  void verifiesTheInstalledModuleAgainstCppDotNetAndLegacyAgents() throws Exception {
    try (var lab = new ComposeLab("")) {
      var agents = List.of("cpp", "dotnet", "legacy");
      lab.buildLegacy();
      lab.start(agents);
      try (var gateway = lab.gateway(Gateway.Installation.UPLOAD)) {
        lab.connect(gateway, agents);
        // Exercise the Gateway's pending-upgrade path with the same candidate archive.
        var configurations = new HashMap<String, JsonNode>();
        for (var name : agents) {
          configurations.put(name, gateway.device(name).required("config"));
        }
        gateway.reinstall();
        for (var name : agents) {
          gateway.awaitStatus(name, "Connected");
          assertEquals(configurations.get(name), gateway.device(name).required("config"), name);
        }
        lab.run(
            "inventory",
            180,
            "uv",
            "run",
            "audit_mapping.py",
            "--endpoint",
            gateway.endpoint(),
            "--output",
            lab.directory.resolve("inventory.json").toString());
        System.out.println(Files.readString(lab.directory.resolve("inventory.log")));
        checkInventory(lab.directory.resolve("inventory.json"));
        lab.run(
            "live",
            150,
            "uv",
            "run",
            "verify_ua.py",
            "--endpoint",
            gateway.endpoint(),
            "--restart");
        System.out.println(Files.readString(lab.directory.resolve("live.log")));
        gateway.awaitStatus("legacy", "Connected");
        gateway.awaitWorkers("cpp", "dotnet", "legacy");
      }
    }
  }

  private void checkInventory(Path path) throws Exception {
    var inventory = Gateway.JSON.readTree(path.toFile());
    var schemas = new HashMap<String, String>();
    int declarations = 0;
    for (var agent : inventory.required("agents")) {
      assertNull(schemas.put(agent.required("id").asText(), agent.required("schema").asText()));
      int count = agent.required("itemCount").asInt();
      assertTrue(count > 0, agent::toString);
      declarations += count;
    }
    assertEquals(Map.of("cpp", "2.3", "dotnet", "2.7", "legacy", "1.3"), schemas);
    assertEquals(declarations, inventory.required("items").size());
    for (var item : inventory.required("items")) {
      assertFalse(item.required("checks").isEmpty(), item::toString);
      for (var check : item.required("checks")) {
        // Some C++ declarations supply no units. Every other comparison must run and pass.
        if (check.required("status").asText().equals("skip")
            && check.required("name").asText().equals("EngineeringUnits")
            && item.required("units").asText().isEmpty()) continue;
        assertEquals("pass", check.required("status").asText(), item::toString);
      }
    }
  }
}
