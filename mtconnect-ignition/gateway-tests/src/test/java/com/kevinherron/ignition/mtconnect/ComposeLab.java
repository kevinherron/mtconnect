package com.kevinherron.ignition.mtconnect;

import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The project, network, ports, logs and writable station directories belong to one test. */
final class ComposeLab implements AutoCloseable {
  final Path directory =
      Files.createTempDirectory(Path.of("target"), "mtc-ignition-").toAbsolutePath();
  final String project = directory.getFileName().toString();
  private final Path lab;
  private final Map<String, String> environment = new HashMap<>();
  private boolean started;
  private boolean builtLegacy;

  ComposeLab(String path) throws IOException {
    lab = Path.of("../../interop").resolve(path).toRealPath();
    System.out.println("Interop logs and captures in " + directory);
    env("COMPOSE_PROJECT_NAME", project);
    env("COMPOSE_FILE", lab.resolve("compose.yaml").toString());
    env("COMPOSE_DISABLE_ENV_FILE", "true");
    env("COMPOSE_PROGRESS", "plain");
    env("PYTHONOPTIMIZE", "0");
  }

  void env(String key, String value) {
    environment.put(key, value);
  }

  void buildLegacy() throws Exception {
    run("build", 600, "docker", "compose", "build", "legacy");
    builtLegacy = true;
  }

  void start(List<String> services) throws Exception {
    // A dynamic Docker port can change when a verifier stops and starts a container.
    // Acquire distinct loopback ports together, then keep them pinned for this project.
    var sockets = new ArrayList<ServerSocket>();
    try {
      for (String name : services) {
        var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        sockets.add(socket);
        env(
            "MTC_" + name.toUpperCase(Locale.ROOT) + "_PORT",
            String.valueOf(socket.getLocalPort()));
      }
    } finally {
      for (var socket : sockets) socket.close();
    }
    started = true;
    run("up", 300, "docker", "compose", "up", "-d", "--wait", "--wait-timeout", "90");
  }

  Gateway gateway(Gateway.Installation installation) throws Exception {
    return Gateway.start(
        project + "_default", null, directory.resolve("gateway.log"), installation);
  }

  void connect(Gateway gateway, List<String> agents) throws Exception {
    for (String name : agents) gateway.create(name, "http://" + name + ":5000/");
    for (String name : agents) gateway.awaitStatus(name, "Connected");
  }

  void run(String phase, int timeout, String... command) throws Exception {
    run(phase, timeout, process -> {}, command);
  }

  @FunctionalInterface
  interface OnStart {
    void setup(Process process) throws Exception;
  }

  void run(String phase, int timeout, OnStart onStart, String... command) throws Exception {
    var log = directory.resolve(phase + ".log");
    var builder = new ProcessBuilder(command).directory(lab.toFile());
    // Ignore exported overrides for a developer's existing lab.
    var env = builder.environment();
    env.keySet().removeIf(k -> k.startsWith("MTC_") || k.startsWith("COMPOSE_"));
    env.putAll(environment);
    var process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
    try {
      onStart.setup(process);
      boolean finished = process.waitFor(timeout, SECONDS);
      if (!finished || process.exitValue() != 0) {
        String status = finished ? "exit " + process.exitValue() : "timeout after " + timeout + "s";
        throw new AssertionError(phase + " failed (" + status + "), see " + log + "\n" + tail(log));
      }
    } finally {
      if (process.isAlive()) {
        process.descendants().toList().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly().waitFor(5, SECONDS);
      }
    }
  }

  private static String tail(Path log) throws IOException {
    try (var input = Files.newInputStream(log)) {
      input.skipNBytes(Math.max(0, Files.size(log) - 16_384));
      return new String(input.readNBytes(16_384), java.nio.charset.StandardCharsets.UTF_8);
    }
  }

  @Override
  public void close() throws Exception {
    try {
      if (started) run("compose", 30, "docker", "compose", "logs", "--no-color");
    } finally {
      if (started) run("down", 60, "docker", "compose", "down", "-v", "--timeout", "5");
      if (builtLegacy) run("image", 30, "docker", "image", "rm", "--no-prune", project + "-legacy");
    }
  }
}
