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

  public String sender() {
    return element.attribute("sender");
  }

  /** Whether the agent is in test mode. Part 1 defaults an omitted testIndicator to false. */
  public boolean testIndicator() {
    return element.flag("testIndicator");
  }

  /** Agent validation flag, or null for a header that does not report validation. */
  public Boolean validation() {
    return element.attribute("validation") == null ? null : element.flag("validation");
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
    BigInteger n = unsigned(element.attribute(key), key);
    if (n == null) {
      return null;
    }
    // The storage rule explicitly permits this single value beyond the header's UInt32 range.
    if (key.equals("assetBufferSize")
        && n.equals(BigInteger.valueOf(UNLIMITED_ASSET_BUFFER_SIZE))) {
      return UNLIMITED_ASSET_BUFFER_SIZE;
    }
    if (n.bitLength() > 32) {
      throw new MtConnectParseException(key + " exceeds UInt32");
    }
    return n.longValue();
  }

  static BigInteger unsigned(String value, String key) throws MtConnectParseException {
    if (value == null) {
      return null;
    }
    if (value.length() <= 20
        && !value.isEmpty()
        && value.chars().allMatch(c -> c >= '0' && c <= '9')) {
      BigInteger n = new BigInteger(value);
      if (n.bitLength() <= 64) {
        return n;
      }
    }
    throw new MtConnectParseException("Invalid UInt64 for " + key);
  }

  static Instant timestamp(String text) throws MtConnectParseException {
    if (text == null || text.isBlank()) {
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
}
