package com.kevinherron.mtconnect;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** In-process, loopback-only MTConnect peer. All handlers run on disposable worker threads. */
final class TestAgent implements AutoCloseable {
  private final ExecutorService workers = Executors.newCachedThreadPool();
  private final HttpServer server;

  TestAgent(HttpHandler handler) throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(workers);
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            handler.handle(exchange);
          }
        });
    server.start();
  }

  MtConnectClient.Builder client() {
    return MtConnectClient.builder(
        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/gateway"));
  }

  static void send(HttpExchange exchange, int status, String xml) throws IOException {
    byte[] bytes = xml.getBytes(UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/xml");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
  }

  static void multipart(HttpExchange exchange, String wire) throws IOException {
    exchange
        .getResponseHeaders()
        .set("Content-Type", "multipart/x-mixed-replace; Boundary = \"bnd\"");
    exchange.sendResponseHeaders(200, 0);
    var output = exchange.getResponseBody();
    output.write(wire.getBytes(UTF_8));
    output.flush();
  }

  @Override
  public void close() {
    workers.shutdownNow();
    server.stop(0);
  }
}
