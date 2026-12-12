package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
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

  private static final StatusCode BAD_NO_DATA = new StatusCode(StatusCodes.Bad_NoData);
  private static final StatusCode BAD_DECODING_ERROR =
      new StatusCode(StatusCodes.Bad_DecodingError);

  final NodeId dataType;

  AssetValue(NodeId dataType) {
    this.dataType = dataType;
  }

  boolean array() {
    return this == STRINGS || this == DIMENSION;
  }

  DataValue decode(Object raw, DateTime timestamp) {
    return decode(raw, timestamp, DateTime.now());
  }

  DataValue decode(Object raw, DateTime timestamp, DateTime serverTime) {
    if (!(raw instanceof String text) || this == TEXT) {
      return good(raw, timestamp, serverTime);
    }
    String value = text.strip();
    if (value.isEmpty()) {
      return bad(BAD_NO_DATA, timestamp, serverTime);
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
            case STRINGS -> parseStrings(value);
            case TIME ->
                new DateTime(
                    value.indexOf('T') >= 0
                        ? Instant.parse(value)
                        : LocalDate.parse(value).atStartOfDay().toInstant(ZoneOffset.UTC));
            case INTEGER -> Integer.valueOf(value);
            case COUNT -> uint(Long.parseLong(value));
            case SIZE -> ulong(value);
            case NUMBER -> number(value);
            case DIMENSION -> parseDimension(value);
            default -> throw new IllegalStateException(name());
          };
      return good(parsed, timestamp, serverTime);
    } catch (IllegalArgumentException | DateTimeException | ArithmeticException e) {
      // Keep the advertised type and the original lexical value in Xml.
      return bad(BAD_DECODING_ERROR, timestamp, serverTime);
    }
  }

  static double number(String value) {
    return number(value, 0, value.length());
  }

  private static double number(String value, int start, int end) {
    if (!isDecimal(value, start, end)) {
      throw new NumberFormatException();
    }
    String slice = (start == 0 && end == value.length()) ? value : value.substring(start, end);
    double number = Double.parseDouble(slice);
    if (!Double.isFinite(number)) {
      throw new NumberFormatException();
    }
    return number;
  }

  // Matches [+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)? without allocating.
  static boolean isDecimal(String value) {
    return isDecimal(value, 0, value.length());
  }

  private static boolean isDecimal(String value, int start, int end) {
    int i = start;
    if (i >= end) {
      return false;
    }
    char c = value.charAt(i);
    if (c == '+' || c == '-') {
      i++;
      if (i >= end) {
        return false;
      }
    }

    int digits = 0;
    while (i < end) {
      char d = value.charAt(i);
      if (d >= '0' && d <= '9') {
        digits++;
        i++;
      } else {
        break;
      }
    }
    if (i < end && value.charAt(i) == '.') {
      i++;
      while (i < end) {
        char d = value.charAt(i);
        if (d >= '0' && d <= '9') {
          digits++;
          i++;
        } else {
          break;
        }
      }
    }
    if (digits == 0) {
      return false;
    }

    if (i < end) {
      char exp = value.charAt(i);
      if (exp != 'e' && exp != 'E') {
        return false;
      }
      i++;
      if (i < end) {
        char sign = value.charAt(i);
        if (sign == '+' || sign == '-') {
          i++;
        }
      }
      int expDigits = 0;
      while (i < end) {
        char d = value.charAt(i);
        if (d >= '0' && d <= '9') {
          expDigits++;
          i++;
        } else {
          return false;
        }
      }
      if (expDigits == 0) {
        return false;
      }
    }
    return true;
  }

  private static Double[] parseDimension(String value) {
    int len = value.length();
    int i = 0;
    int count = 0;
    Double d0 = null;
    Double d1 = null;
    Double d2 = null;

    while (i < len) {
      while (i < len && isRegexWhitespace(value.charAt(i))) {
        i++;
      }
      if (i == len) {
        break;
      }
      int start = i;
      while (i < len && !isRegexWhitespace(value.charAt(i))) {
        i++;
      }
      if (count == 3) {
        throw new IllegalArgumentException();
      }
      double parsed = number(value, start, i);
      switch (count) {
        case 0 -> d0 = parsed;
        case 1 -> d1 = parsed;
        case 2 -> d2 = parsed;
        default -> throw new IllegalArgumentException();
      }
      count++;
    }

    return switch (count) {
      case 1 -> new Double[] {d0};
      case 2 -> new Double[] {d0, d1};
      case 3 -> new Double[] {d0, d1, d2};
      default -> throw new IllegalArgumentException();
    };
  }

  private static boolean isRegexWhitespace(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r';
  }

  private static String[] parseStrings(String value) {
    int comma = value.indexOf(',');
    if (comma < 0) {
      return new String[] {value};
    }

    int count = 2;
    for (int i = comma + 1; (i = value.indexOf(',', i)) >= 0; i++) {
      count++;
    }

    String[] result = new String[count];
    int start = 0;
    int index = 0;
    while (true) {
      int end = comma < 0 ? value.length() : comma;
      int trimmedStart = start;
      while (trimmedStart < end && Character.isWhitespace(value.charAt(trimmedStart))) {
        trimmedStart++;
      }
      int trimmedEnd = end;
      while (trimmedEnd > trimmedStart && Character.isWhitespace(value.charAt(trimmedEnd - 1))) {
        trimmedEnd--;
      }
      result[index++] = trimmedStart == trimmedEnd ? "" : value.substring(trimmedStart, trimmedEnd);
      if (comma < 0) {
        break;
      }
      start = comma + 1;
      comma = value.indexOf(',', start);
    }
    return result;
  }

  private static DataValue good(Object value, DateTime timestamp, DateTime serverTime) {
    return new DataValue(new Variant(value), StatusCode.GOOD, timestamp, serverTime);
  }

  private static DataValue bad(StatusCode status, DateTime timestamp, DateTime serverTime) {
    return new DataValue(Variant.NULL_VALUE, status, timestamp, serverTime);
  }
}
