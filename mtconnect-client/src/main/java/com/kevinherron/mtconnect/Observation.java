package com.kevinherron.mtconnect;

import java.math.BigInteger;
import java.time.Instant;
import java.util.AbstractList;
import java.util.List;
import java.util.Objects;
import java.util.StringTokenizer;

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
  public String type() {
    return element.localName();
  }

  public String value() {
    return element.text();
  }

  public boolean unavailable() {
    return "UNAVAILABLE".equals(value().strip())
        || element.flag("isUnavailable")
        || ("CONDITION".equals(category) && "Unavailable".equals(type()));
  }

  /** Asset identity for a lifecycle event, or null if the observation designates no asset. */
  public String assetId() {
    if (!"EVENT".equals(category) || unavailable()) {
      return null;
    }
    return switch (type()) {
      case "AssetAdded", "AssetChanged", "AssetRemoved" ->
          value().isBlank() ? null : value().strip();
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
    var tokens = new StringTokenizer(value());
    double[] values = new double[tokens.countTokens()];
    if (values.length == 0) {
      throw new NumberFormatException("Empty numeric observation");
    }
    for (int i = 0; i < values.length; i++) {
      String token = tokens.nextToken();
      values[i] =
          switch (token) {
            case "INF" -> Double.POSITIVE_INFINITY;
            case "-INF" -> Double.NEGATIVE_INFINITY;
            default -> Double.parseDouble(token);
          };
    }
    return values;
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
    double[] values = numbers();
    if (count != values.length
        || !Double.isFinite(rate)
        || rate <= 0
        || (count - 1) * 1e9 / rate > Long.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid sampleCount or sampleRate");
    }

    // Compute each offset independently to avoid accumulating per-sample rounding error.
    return new AbstractList<>() {
      @Override
      public int size() {
        return count;
      }

      @Override
      public Point get(int index) {
        Objects.checkIndex(index, count);
        long offset = Math.round((count - 1 - index) * 1e9 / rate);
        return new Point(timestamp.minusNanos(offset), values[index]);
      }
    };
  }

  public record Point(Instant timestamp, double value) {}

  /** Rows of a data set or table, including removal markers. */
  public List<Entry> entries() {
    return element.children().stream()
        .filter(e -> e.localName().endsWith("Entry"))
        .map(Entry::new)
        .toList();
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
      return element.children().stream().filter(e -> e.localName().endsWith("Cell")).toList();
    }
  }
}
