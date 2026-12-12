package com.kevinherron.ignition.mtconnect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.Testcontainers;

/** Run the independent XML and OPC UA comparisons on a private copy of the six C++ stations. */
@Tag("simulation")
class SimulationIT {
  private static final List<String> STATIONS =
      List.of("reference", "modern", "behavior", "v13", "v18", "v28");

  @Test
  void verifiesMappingsSubscriptionsAndRecoveryAcrossSchemaVersions() throws Exception {
    try (var lab = new ComposeLab("comprehensive")) {
      lab.env("MTC_STATION_DIR", lab.directory.resolve("stations").toString());
      String schemas = System.getProperty("gateway.schemas");
      if (schemas != null) {
        var root = Path.of(schemas).toRealPath();
        if (!Files.isRegularFile(root.resolve("Common/xlink.xsd"))) {
          throw new IOException("Missing Common/xlink.xsd under " + root);
        }
        lab.env("MTC_XSD_DIR", root.toString());
      }
      lab.run("generate", 30, "python3", "simulation.py", "generate");
      var services = new ArrayList<>(STATIONS);
      services.add("control");
      lab.start(services);
      try (var gateway = lab.gateway(Gateway.Installation.PRELOAD_WITH_HOST_ACCESS)) {
        lab.connect(gateway, STATIONS);
        var capture = lab.directory.resolve("capture");
        var command =
            new ArrayList<>(
                List.of(
                    "uv",
                    "run",
                    "suite.py",
                    "--project",
                    lab.project,
                    "--ignition-endpoint",
                    gateway.endpoint(),
                    "--output",
                    capture.toString()));
        if (schemas == null) command.add("--no-xsd");
        lab.run(
            "simulation",
            600,
            process -> connectControlledAgents(gateway, capture, process),
            command.toArray(String[]::new));
        var snapshot = Gateway.JSON.readTree(capture.resolve("capture.json").toFile());
        assertEquals(gateway.endpoint(), snapshot.required("endpoint").asText());
        var agents = new HashSet<String>();
        for (var agent : snapshot.required("agents")) agents.add(agent.required("id").asText());
        assertEquals(Set.copyOf(STATIONS), agents);
        System.out.println(Files.readString(lab.directory.resolve("simulation.log")));
        gateway.awaitStatus("behavior", "Connected");
      }
    }
  }

  private void connectControlledAgents(Gateway gateway, Path capture, Process process)
      throws Exception {
    // The Python suite binds two loopback ports and atomically publishes them before
    // waiting for the peer device to synchronize. Only these listeners are forwarded.
    var ready = capture.resolve("ports.json");
    Await.until(
        Duration.ofSeconds(60),
        () -> assertTrue(!process.isAlive() || Files.exists(ready), "Waiting for " + ready));
    if (!process.isAlive()) return; // ComposeLab reports the verifier's failure and log.
    var ports = Gateway.JSON.readTree(ready.toFile());
    for (String agent : List.of("mill", "peer")) {
      int port = ports.required(agent).intValue();
      assertTrue(port > 0 && port <= 65535, agent);
      Testcontainers.exposeHostPorts(port);
      gateway.create(agent, "http://host.testcontainers.internal:" + port + "/");
    }
  }
}
