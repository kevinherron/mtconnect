package com.kevinherron.mtconnect;

import java.math.BigInteger;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable MTConnect query options. Supply literal device names, XPath and IDs. The client
 * performs percent encoding when constructing the request.
 */
public final class Query {
  private static final Query EMPTY = new Query(null, List.of(), Map.of());
  private static final Set<String> DEVICE_TYPES = Set.of("Device", "Agent");
  private static final Set<String> PROBE_PARAMS = Set.of("deviceType");
  private static final Set<String> CURRENT_PARAMS =
      Set.of("deviceType", "path", "at", "interval", "frequency");
  private static final Set<String> SAMPLE_PARAMS =
      Set.of("deviceType", "path", "from", "to", "count", "interval", "frequency", "heartbeat");
  private static final Set<String> ASSETS_PARAMS = Set.of("count", "type", "removed");
  private static final char[] HEX = "0123456789ABCDEF".toCharArray();

  private final String device;
  private final List<String> ids;
  private final Map<String, String> parameters;

  private Query(String device, List<String> ids, Map<String, String> parameters) {
    this.device = device;
    this.ids = ids;
    this.parameters = parameters;
  }

  public static Query empty() {
    return EMPTY;
  }

  public Query device(String nameOrUuid) {
    return new Query(segment(nameOrUuid), ids, parameters);
  }

  public Query deviceType(String type) {
    require(DEVICE_TYPES.contains(type), "Expected Device or Agent");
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
    List<String> encoded;
    if (assetIds.length == 1) {
      encoded = List.of(segment(assetIds[0]));
    } else {
      var list = new ArrayList<String>(assetIds.length);
      for (String assetId : assetIds) {
        list.add(segment(assetId));
      }
      encoded = Collections.unmodifiableList(list);
    }
    return new Query(device, encoded, parameters);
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
    StringBuilder uri = new StringBuilder(prefix.length() + 32);
    uri.append(prefix);
    if (!prefix.endsWith("/")) {
      uri.append('/');
    }
    if (device != null) {
      uri.append(device).append('/');
    }
    if (ids.isEmpty()) {
      uri.append(operation);
    } else {
      uri.append("asset/");
      for (int i = 0; i < ids.size(); i++) {
        if (i > 0) {
          uri.append(';');
        }
        uri.append(ids.get(i));
      }
    }

    if (!parameters.isEmpty()) {
      char separator = '?';
      for (var entry : parameters.entrySet()) {
        uri.append(separator).append(entry.getKey()).append('=');
        appendEncoded(uri, entry.getValue());
        separator = '&';
      }
    }
    return URI.create(uri.toString());
  }

  private void validate(String operation, boolean stream) {
    Set<String> allowed =
        switch (operation) {
          case "probe" -> PROBE_PARAMS;
          case "current" -> CURRENT_PARAMS;
          case "sample" -> SAMPLE_PARAMS;
          case "assets" -> ASSETS_PARAMS;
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
    String count = parameters.get("count");
    if (count != null && count.startsWith("-")) {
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
    int len = text.length();
    int i = 0;
    while (i < len && isUnreserved(text.charAt(i))) {
      i++;
    }
    if (i == len) {
      return text;
    }
    var out = new StringBuilder(len + 16);
    appendEncoded(out, text);
    return out.toString();
  }

  private static void appendEncoded(StringBuilder out, String text) {
    int len = text.length();
    int i = 0;
    while (i < len && isUnreserved(text.charAt(i))) {
      i++;
    }
    if (i == len) {
      out.append(text);
      return;
    }
    if (i > 0) {
      out.append(text, 0, i);
    }
    for (; i < len; i++) {
      char c = text.charAt(i);
      if (isUnreserved(c)) {
        out.append(c);
      } else if (c < 0x80) {
        appendPercentEncoded(out, c);
      } else if (c < 0x800) {
        appendPercentEncoded(out, 0xC0 | (c >> 6));
        appendPercentEncoded(out, 0x80 | (c & 0x3F));
      } else if (Character.isHighSurrogate(c)
          && i + 1 < len
          && Character.isLowSurrogate(text.charAt(i + 1))) {
        int cp = Character.toCodePoint(c, text.charAt(++i));
        appendPercentEncoded(out, 0xF0 | (cp >> 18));
        appendPercentEncoded(out, 0x80 | ((cp >> 12) & 0x3F));
        appendPercentEncoded(out, 0x80 | ((cp >> 6) & 0x3F));
        appendPercentEncoded(out, 0x80 | (cp & 0x3F));
      } else if (Character.isSurrogate(c)) {
        appendPercentEncoded(out, 0xEF);
        appendPercentEncoded(out, 0xBF);
        appendPercentEncoded(out, 0xBD);
      } else {
        appendPercentEncoded(out, 0xE0 | (c >> 12));
        appendPercentEncoded(out, 0x80 | ((c >> 6) & 0x3F));
        appendPercentEncoded(out, 0x80 | (c & 0x3F));
      }
    }
  }

  private static boolean isUnreserved(char c) {
    return (c >= 'A' && c <= 'Z')
        || (c >= 'a' && c <= 'z')
        || (c >= '0' && c <= '9')
        || c == '-'
        || c == '_'
        || c == '.'
        || c == '~';
  }

  private static void appendPercentEncoded(StringBuilder out, int b) {
    out.append('%').append(HEX[(b >> 4) & 0xF]).append(HEX[b & 0xF]);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
