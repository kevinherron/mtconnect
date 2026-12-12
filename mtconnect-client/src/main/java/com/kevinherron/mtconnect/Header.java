package com.kevinherron.mtconnect;

import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * Common and document-specific header properties. Absent optional properties are null. All sequence
 * values are unsigned and can exceed Long.MAX_VALUE.
 */
public record Header(
    BigInteger instanceId,
    Instant creationTime,
    Instant deviceModelChangeTime,
    Long bufferSize,
    Long assetBufferSize,
    Long assetCount,
    BigInteger firstSequence,
    BigInteger lastSequence,
    BigInteger nextSequence,
    XmlElement element) {
  /** Part 1 §4.1.4 reserves this assetBufferSize for unlimited asset storage. */
  public static final long UNLIMITED_ASSET_BUFFER_SIZE = 1L << 32;

  private static final long MAX_UINT32 = 0xFFFF_FFFFL;
  private static final long MAX_UINT64_DIV_10 = 1844674407370955161L;

  public String sender() {
    return element.attribute("sender");
  }

  /** Whether the agent is in test mode. Part 1 defaults an omitted testIndicator to false. */
  public boolean testIndicator() {
    return element.flag("testIndicator");
  }

  /** Agent validation flag, or null for a header that does not report validation. */
  public Boolean validation() {
    String value = element.attribute("validation");
    return value == null ? null : ("true".equals(value) || "1".equals(value));
  }

  /** Agent-reported version. For schema selection use {@link MtConnectDocument#schemaVersion()}. */
  public String version() {
    return element.attribute("version");
  }

  static Header read(XmlElement element) throws MtConnectParseException {
    return new Header(
        unsigned(element.required("instanceId"), "instanceId"),
        timestamp(element.attribute("creationTime")),
        timestamp(element.attribute("deviceModelChangeTime")),
        size(element, "bufferSize"),
        size(element, "assetBufferSize"),
        size(element, "assetCount"),
        unsigned(element.attribute("firstSequence"), "firstSequence"),
        unsigned(element.attribute("lastSequence"), "lastSequence"),
        unsigned(element.attribute("nextSequence"), "nextSequence"),
        element);
  }

  private static Long size(XmlElement element, String key) throws MtConnectParseException {
    String value = element.attribute(key);
    if (value == null) {
      return null;
    }

    long unsigned = parseUnsignedLong(value, key);

    // The storage rule explicitly permits this single value beyond the header's UInt32 range.
    if (key.equals("assetBufferSize") && unsigned == UNLIMITED_ASSET_BUFFER_SIZE) {
      return UNLIMITED_ASSET_BUFFER_SIZE;
    }
    if (Long.compareUnsigned(unsigned, MAX_UINT32) > 0) {
      throw new MtConnectParseException(key + " exceeds UInt32");
    }
    return unsigned;
  }

  static BigInteger unsigned(String value, String key) throws MtConnectParseException {
    if (value == null) {
      return null;
    }

    int len = value.length();
    if (len == 0 || len > 20) {
      throw new MtConnectParseException("Invalid UInt64 for " + key);
    }

    if (len <= 18) {
      long result = 0;
      for (int i = 0; i < len; i++) {
        int d = value.charAt(i) - '0';
        if (d < 0 || d > 9) {
          throw new MtConnectParseException("Invalid UInt64 for " + key);
        }
        result = result * 10 + d;
      }
      return BigInteger.valueOf(result);
    }

    long unsigned = parseUnsignedLong(value, key);
    if (unsigned >= 0) {
      return BigInteger.valueOf(unsigned);
    }
    return new BigInteger(value);
  }

  private static long parseUnsignedLong(String value, String key) throws MtConnectParseException {
    int len = value.length();
    if (len == 0 || len > 20) {
      throw new MtConnectParseException("Invalid UInt64 for " + key);
    }

    long unsigned = 0;
    for (int i = 0; i < len; i++) {
      int d = value.charAt(i) - '0';
      if (d < 0 || d > 9) {
        throw new MtConnectParseException("Invalid UInt64 for " + key);
      }
      if (Long.compareUnsigned(unsigned, MAX_UINT64_DIV_10) > 0
          || (unsigned == MAX_UINT64_DIV_10 && d > 5)) {
        throw new MtConnectParseException("Invalid UInt64 for " + key);
      }
      unsigned = unsigned * 10 + d;
    }
    return unsigned;
  }

  static Instant timestamp(String text) throws MtConnectParseException {
    if (text == null || text.isEmpty()) {
      return null;
    }

    Instant fast = parseUtcFast(text);
    if (fast != null) {
      return fast;
    }

    if (text.isBlank()) {
      return null;
    }

    // Legacy Part 1 permits arbitrary fractional precision. Expose nanoseconds via Instant
    // and leave the complete lexical timestamp in the XML element.
    int dot = text.indexOf('.');
    if (dot >= 0 && dot + 10 < text.length()) {
      int end = dot + 1;
      while (end < text.length() && text.charAt(end) >= '0' && text.charAt(end) <= '9') {
        end++;
      }
      if (end > dot + 10) {
        text = text.substring(0, dot + 10) + text.substring(end);
      }
    }
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      throw new MtConnectParseException("Invalid MTConnect timestamp", e);
    }
  }

  private static Instant parseUtcFast(String text) {
    int len = text.length();
    if (len < 20
        || text.charAt(len - 1) != 'Z'
        || text.charAt(4) != '-'
        || text.charAt(7) != '-'
        || text.charAt(10) != 'T'
        || text.charAt(13) != ':'
        || text.charAt(16) != ':') {
      return null;
    }

    int year = parse4Digits(text, 0);
    int month = parse2Digits(text, 5);
    int day = parse2Digits(text, 8);
    int hour = parse2Digits(text, 11);
    int minute = parse2Digits(text, 14);
    int second = parse2Digits(text, 17);
    if (year < 0
        || month < 1
        || month > 12
        || day < 1
        || day > daysInMonth(year, month)
        || hour < 0
        || hour > 23
        || minute < 0
        || minute > 59
        || second < 0
        || second > 59) {
      return null;
    }

    int nanos = 0;
    if (len > 20) {
      if (len == 21 || text.charAt(19) != '.') {
        return null;
      }
      int fracDigits = len - 21;
      int take = Math.min(fracDigits, 9);
      for (int i = 0; i < take; i++) {
        int d = text.charAt(20 + i) - '0';
        if (d < 0 || d > 9) {
          return null;
        }
        nanos = nanos * 10 + d;
      }
      for (int i = 9; i < fracDigits; i++) {
        int d = text.charAt(20 + i) - '0';
        if (d < 0 || d > 9) {
          return null;
        }
      }
      for (int i = take; i < 9; i++) {
        nanos *= 10;
      }
    }

    long epochDays = epochDays(year, month, day);
    long epochSecond = epochDays * 86_400L + hour * 3_600L + minute * 60L + second;
    return Instant.ofEpochSecond(epochSecond, nanos);
  }

  private static int parse2Digits(String s, int offset) {
    int d0 = s.charAt(offset) - '0';
    int d1 = s.charAt(offset + 1) - '0';
    if ((d0 | d1) < 0 || d0 > 9 || d1 > 9) {
      return -1;
    }
    return d0 * 10 + d1;
  }

  private static int parse4Digits(String s, int offset) {
    int hi = parse2Digits(s, offset);
    int lo = parse2Digits(s, offset + 2);
    if ((hi | lo) < 0) {
      return -1;
    }
    return hi * 100 + lo;
  }

  private static int daysInMonth(int year, int month) {
    return switch (month) {
      case 4, 6, 9, 11 -> 30;
      case 2 -> ((year & 3) == 0 && (year % 100 != 0 || year % 400 == 0)) ? 29 : 28;
      default -> 31;
    };
  }

  private static long epochDays(int year, int month, int day) {
    long y = month <= 2 ? year - 1 : year;
    long era = (y >= 0 ? y : y - 399) / 400;
    long yoe = y - era * 400;
    long doy = (153 * (month + (month > 2 ? -3 : 9)) + 2) / 5 + day - 1;
    long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    return era * 146097 + doe - 719468;
  }
}
