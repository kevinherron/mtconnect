package com.kevinherron.mtconnect;

import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Immutable MTConnect query options. Supply literal device names, XPath and IDs. The client
 * performs percent encoding when constructing the request.
 */
public final class Query {
  private final String device;
  private final List<String> ids;
  private final Map<String, String> parameters;

  private Query(String device, List<String> ids, Map<String, String> parameters) {
    this.device = device;
    this.ids = ids;
    this.parameters = parameters;
  }

  public static Query empty() {
    return new Query(null, List.of(), Map.of());
  }

  public Query device(String nameOrUuid) {
    return new Query(segment(nameOrUuid), ids, parameters);
  }

  public Query deviceType(String type) {
    require(Set.of("Device", "Agent").contains(type), "Expected Device or Agent");
    return with("deviceType", type);
  }

  public Query path(String xpath) {
    return with("path", xpath);
  }

  /** Select a historical current snapshot. Incompatible with streaming. */
  public Query at(BigInteger sequence) {
    return sequence("at", sequence);
  }

  public Query from(BigInteger sequence) {
    return sequence("from", sequence);
  }

  public Query to(BigInteger sequence) {
    require(sequence.signum() > 0, "to must be positive");
    return sequence("to", sequence);
  }

  /**
   * Request a nonzero record count. Negative counts select a backward sample window and require a
   * non-streaming sample request without {@code to}. Results remain in ascending sequence order.
   */
  public Query count(long count) {
    require(count != 0, "count must be nonzero");
    return with("count", Long.toString(count));
  }

  /** Use multipart delivery. Only sample streams allow an interval of zero. */
  public Query interval(Duration interval) {
    return with("interval", millis(interval, true));
  }

  /** Request heartbeats for a sample stream configured with {@link #interval(Duration)}. */
  public Query heartbeat(Duration heartbeat) {
    return with("heartbeat", millis(heartbeat, false));
  }

  /** Legacy (pre-1.2) streaming interval. */
  public Query frequency(Duration frequency) {
    return with("frequency", millis(frequency, true));
  }

  /** Request specific assets by ID. Supply each literal ID as a separate argument. */
  public Query assetIds(String... assetIds) {
    require(assetIds.length > 0, "Expected at least one asset ID");
    return new Query(device, Arrays.stream(assetIds).map(Query::segment).toList(), parameters);
  }

  public Query type(String assetType) {
    return with("type", assetType);
  }

  /** Include removed assets in addition to active assets. */
  public Query removed(boolean include) {
    return with("removed", Boolean.toString(include));
  }

  private Query sequence(String key, BigInteger value) {
    require(value.signum() >= 0 && value.bitLength() <= 64, "Expected UInt64 for " + key);
    return with(key, value.toString());
  }

  private static String millis(Duration duration, boolean zeroAllowed) {
    long ms = duration.toMillis();
    require(ms > 0 || (zeroAllowed && duration.isZero()), "Expected positive milliseconds");
    return Long.toString(ms);
  }

  private Query with(String key, String value) {
    var copy = new LinkedHashMap<>(parameters);
    copy.put(key, Objects.requireNonNull(value));
    return new Query(device, ids, copy);
  }

  URI uri(URI base, String operation, boolean stream) {
    validate(operation, stream);

    String prefix = base.toASCIIString();
    StringBuilder uri = new StringBuilder(prefix);
    if (!prefix.endsWith("/")) {
      uri.append('/');
    }
    if (device != null) {
      uri.append(device).append('/');
    }
    if (ids.isEmpty()) {
      uri.append(operation);
    } else {
      uri.append("asset/").append(String.join(";", ids));
    }

    if (!parameters.isEmpty()) {
      uri.append('?')
          .append(
              parameters.entrySet().stream()
                  .map(p -> p.getKey() + "=" + encode(p.getValue()))
                  .collect(Collectors.joining("&")));
    }
    return URI.create(uri.toString());
  }

  private void validate(String operation, boolean stream) {
    Set<String> allowed =
        switch (operation) {
          case "probe" -> Set.of("deviceType");
          case "current" -> Set.of("deviceType", "path", "at", "interval", "frequency");
          case "sample" ->
              Set.of(
                  "deviceType",
                  "path",
                  "from",
                  "to",
                  "count",
                  "interval",
                  "frequency",
                  "heartbeat");
          case "assets" -> Set.of("count", "type", "removed");
          default -> throw new IllegalArgumentException(operation);
        };
    require(allowed.containsAll(parameters.keySet()), "Unsupported parameter for " + operation);
    require(ids.isEmpty() || operation.equals("assets"), "Asset IDs require an assets request");

    boolean interval = parameters.containsKey("interval");
    boolean frequency = parameters.containsKey("frequency");
    require(!(interval && frequency), "Specify only one of interval or frequency");
    require(
        stream == (interval || frequency), "Use a streaming operation with interval or frequency");
    require(!parameters.containsKey("heartbeat") || interval, "heartbeat requires interval");
    require(!parameters.containsKey("at") || !stream, "at cannot be streamed");
    require(
        !operation.equals("current") || !"0".equals(parameters.get("interval")),
        "current requires a positive interval");

    if (parameters.containsKey("to") && parameters.containsKey("from")) {
      require(
          new BigInteger(parameters.get("to")).compareTo(new BigInteger(parameters.get("from")))
              > 0,
          "to must be greater than from");
    }
    if (parameters.getOrDefault("count", "").startsWith("-")) {
      require(
          operation.equals("sample") && !stream && !parameters.containsKey("to"),
          "Invalid negative count");
    }
  }

  private static String segment(String value) {
    require(!value.isBlank() && !value.equals(".") && !value.equals(".."), "Invalid path segment");
    return encode(value);
  }

  private static String encode(String text) {
    return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
