package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.regex.Pattern;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

/** Only a known field in its native context opts into conversion. */
enum AssetValue {
  TEXT(NodeIds.String),
  STRINGS(NodeIds.String),
  TIME(NodeIds.DateTime),
  FLAG(NodeIds.Boolean),
  INTEGER(NodeIds.Int32),
  COUNT(NodeIds.UInt32),
  SIZE(NodeIds.UInt64),
  NUMBER(NodeIds.Double),
  DIMENSION(NodeIds.Double),
  UNITS(NodeIds.EUInformation),
  RANGE(NodeIds.Range);

  private static final Pattern DECIMAL =
      Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");

  final NodeId dataType;

  AssetValue(NodeId dataType) {
    this.dataType = dataType;
  }

  boolean array() {
    return this == STRINGS || this == DIMENSION;
  }

  DataValue decode(Object raw, DateTime timestamp) {
    if (!(raw instanceof String text) || this == TEXT) {
      return good(raw, timestamp);
    }
    String value = text.strip();
    if (value.isEmpty()) {
      return bad(StatusCodes.Bad_NoData, timestamp);
    }
    try {
      Object parsed =
          switch (this) {
            case FLAG ->
                switch (value) {
                  case "true", "1" -> true;
                  case "false", "0" -> false;
                  default -> throw new IllegalArgumentException();
                };
            case STRINGS ->
                Arrays.stream(value.split(",", -1)).map(String::strip).toArray(String[]::new);
            case TIME ->
                new DateTime(
                    value.contains("T")
                        ? Instant.parse(value)
                        : LocalDate.parse(value).atStartOfDay().toInstant(ZoneOffset.UTC));
            case INTEGER -> Integer.valueOf(value);
            case COUNT -> uint(Long.parseLong(value));
            case SIZE -> ulong(value);
            case NUMBER -> number(value);
            case DIMENSION -> {
              String[] parts = value.split("\\s+", 4);
              if (parts.length > 3) {
                throw new IllegalArgumentException();
              }
              yield Arrays.stream(parts).map(AssetValue::number).toArray(Double[]::new);
            }
            default -> throw new IllegalStateException(name());
          };
      return good(parsed, timestamp);
    } catch (IllegalArgumentException | DateTimeException | ArithmeticException e) {
      // Keep the advertised type and the original lexical value in Xml.
      return bad(StatusCodes.Bad_DecodingError, timestamp);
    }
  }

  static double number(String value) {
    if (!DECIMAL.matcher(value).matches()) {
      throw new NumberFormatException();
    }
    double number = Double.parseDouble(value);
    if (!Double.isFinite(number)) {
      throw new NumberFormatException();
    }
    return number;
  }

  private static DataValue good(Object value, DateTime timestamp) {
    return new DataValue(new Variant(value), StatusCode.GOOD, timestamp, DateTime.now());
  }

  private static DataValue bad(long status, DateTime timestamp) {
    return new DataValue(Variant.NULL_VALUE, new StatusCode(status), timestamp, DateTime.now());
  }
}
