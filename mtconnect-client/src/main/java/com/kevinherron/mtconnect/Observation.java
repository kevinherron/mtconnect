package com.kevinherron.mtconnect;

import java.math.BigInteger;
import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/**
 * A sample, event or condition resolved to its device and component. The local name gives the
 * observation type (e.g. TemperatureTimeSeries) or condition level (e.g. Fault).
 */
public record Observation(
    String deviceUuid,
    String componentId,
    String category,
    String dataItemId,
    BigInteger sequence,
    Instant timestamp,
    XmlElement element) {
  private static final String UNAVAILABLE = "UNAVAILABLE";

  public String type() {
    return element.localName();
  }

  public String value() {
    return element.text();
  }

  public boolean unavailable() {
    return isUnavailableText(element.textSegments())
        || element.flag("isUnavailable")
        || ("CONDITION".equals(category) && "Unavailable".equals(type()));
  }

  private static boolean isUnavailableText(List<String> segments) {
    int matched = 0;
    for (int s = 0; s < segments.size(); s++) {
      String segment = segments.get(s);
      int len = segment.length();
      for (int i = 0; i < len; i++) {
        char c = segment.charAt(i);
        if (matched == 0) {
          if (Character.isWhitespace(c)) {
            continue;
          }
          if (c != UNAVAILABLE.charAt(0)) {
            return false;
          }
          matched = 1;
        } else if (matched < UNAVAILABLE.length()) {
          if (c != UNAVAILABLE.charAt(matched)) {
            return false;
          }
          matched++;
        } else if (!Character.isWhitespace(c)) {
          return false;
        }
      }
    }
    return matched == UNAVAILABLE.length();
  }

  /** Asset identity for a lifecycle event, or null if the observation designates no asset. */
  public String assetId() {
    if (!"EVENT".equals(category)) {
      return null;
    }
    return switch (type()) {
      case "AssetAdded", "AssetChanged", "AssetRemoved" -> {
        if (unavailable()) {
          yield null;
        }
        String text = value().strip();
        yield text.isEmpty() ? null : text;
      }
      default -> null;
    };
  }

  public String quality() {
    return element.attribute("quality");
  }

  /** The explicit condition ID, its native-code fallback, or null for an unqualified transition. */
  public String conditionId() {
    String id = element.attribute("conditionId");
    return id != null ? id : element.attribute("nativeCode");
  }

  /**
   * Decodes a numeric scalar, vector, or time series. Throws NumberFormatException for invalid
   * data.
   */
  public double[] numbers() {
    return numbers(0);
  }

  double[] numbers(int expectedCount) {
    String text = value();
    int len = text.length();
    int i = 0;
    while (i < len && isTokenDelimiter(text.charAt(i))) {
      i++;
    }
    if (i == len) {
      throw new NumberFormatException("Empty numeric observation");
    }

    int start = i;
    while (i < len && !isTokenDelimiter(text.charAt(i))) {
      i++;
    }
    double first = parseDoubleToken(text, start, i);

    while (i < len && isTokenDelimiter(text.charAt(i))) {
      i++;
    }
    if (i == len) {
      return new double[] {first};
    }

    int initialCapacity;
    if (expectedCount > 1) {
      int maxPossible = Math.max(2, (len + 1) / 2);
      initialCapacity = Math.min(expectedCount, maxPossible);
    } else if (len > 64) {
      initialCapacity = countTokens(text, i, len) + 1;
    } else {
      initialCapacity = 4;
    }
    double[] values = new double[initialCapacity];
    values[0] = first;
    int count = 1;

    while (i < len) {
      start = i;
      while (i < len && !isTokenDelimiter(text.charAt(i))) {
        i++;
      }
      if (count == values.length) {
        values = Arrays.copyOf(values, count * 2);
      }
      values[count++] = parseDoubleToken(text, start, i);
      while (i < len && isTokenDelimiter(text.charAt(i))) {
        i++;
      }
    }
    return count == values.length ? values : Arrays.copyOf(values, count);
  }

  private static int countTokens(String text, int offset, int len) {
    int count = 0;
    int i = offset;
    while (i < len) {
      count++;
      while (i < len && !isTokenDelimiter(text.charAt(i))) {
        i++;
      }
      while (i < len && isTokenDelimiter(text.charAt(i))) {
        i++;
      }
    }
    return count;
  }

  private static boolean isTokenDelimiter(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f';
  }

  private static double parseDoubleToken(String text, int start, int end) {
    int tokenLen = end - start;
    if (tokenLen == 3 && text.regionMatches(start, "INF", 0, 3)) {
      return Double.POSITIVE_INFINITY;
    }
    if (tokenLen == 4 && text.regionMatches(start, "-INF", 0, 4)) {
      return Double.NEGATIVE_INFINITY;
    }
    String token = (start == 0 && end == text.length()) ? text : text.substring(start, end);
    return Double.parseDouble(token);
  }

  /**
   * Scalar time series in chronological order. Part 3 section 4.3 places the last point at
   * timestamp. The observation's sample rate takes precedence over the declaration's rate. Invalid
   * counts or rates throw IllegalArgumentException.
   */
  public List<Point> timeSeries(DataItem declaration) {
    if (!"SAMPLE".equals(category)
        || !"TIME_SERIES".equals(declaration.representation())
        || !dataItemId.equals(declaration.id())) {
      throw new IllegalArgumentException("Expected matching time series declaration");
    }

    int count = Integer.parseInt(element.attribute("sampleCount"));
    String frequency = element.attribute("sampleRate");
    if (frequency == null) {
      frequency = declaration.element().attribute("sampleRate");
    }
    if (frequency == null) {
      throw new IllegalArgumentException("Missing sampleRate");
    }
    double rate = Double.parseDouble(frequency);
    double[] values = numbers(count);
    if (count != values.length
        || !Double.isFinite(rate)
        || rate <= 0
        || (count - 1) * 1e9 / rate > Long.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid sampleCount or sampleRate");
    }

    // Compute each offset independently to avoid accumulating per-sample rounding error.
    return new TimeSeries(timestamp, rate, values);
  }

  private static final class TimeSeries extends AbstractList<Point> implements RandomAccess {
    private final Instant timestamp;
    private final double rate;
    private final double[] values;

    TimeSeries(Instant timestamp, double rate, double[] values) {
      this.timestamp = timestamp;
      this.rate = rate;
      this.values = values;
    }

    @Override
    public int size() {
      return values.length;
    }

    @Override
    public Point get(int index) {
      Objects.checkIndex(index, values.length);
      long offset = Math.round((values.length - 1 - index) * 1e9 / rate);
      return new Point(timestamp.minusNanos(offset), values[index]);
    }
  }

  public record Point(Instant timestamp, double value) {}

  /** Rows of a data set or table, including removal markers. */
  public List<Entry> entries() {
    List<XmlElement> children = element.children();
    int size = children.size();
    if (size == 0) {
      return List.of();
    }
    Entry first = null;
    List<Entry> result = null;
    for (int i = 0; i < size; i++) {
      XmlElement child = children.get(i);
      if (child.localName().endsWith("Entry")) {
        Entry entry = new Entry(child);
        if (first == null) {
          first = entry;
        } else {
          if (result == null) {
            result = new ArrayList<>(size);
            result.add(first);
          }
          result.add(entry);
        }
      }
    }
    if (result != null) {
      return Collections.unmodifiableList(result);
    }
    return first != null ? List.of(first) : List.of();
  }

  public record Entry(XmlElement element) {
    public String key() {
      return element.attribute("key");
    }

    public String value() {
      return element.text();
    }

    public boolean removed() {
      return element.flag("removed");
    }

    public List<XmlElement> cells() {
      List<XmlElement> children = element.children();
      int size = children.size();
      if (size == 0) {
        return List.of();
      }
      XmlElement first = null;
      List<XmlElement> result = null;
      for (int i = 0; i < size; i++) {
        XmlElement child = children.get(i);
        if (child.localName().endsWith("Cell")) {
          if (first == null) {
            first = child;
          } else {
            if (result == null) {
              result = new ArrayList<>(size);
              result.add(first);
            }
            result.add(child);
          }
        }
      }
      if (result != null) {
        return Collections.unmodifiableList(result);
      }
      return first != null ? List.of(first) : List.of();
    }
  }
}
