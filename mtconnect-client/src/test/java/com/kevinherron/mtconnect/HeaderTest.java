package com.kevinherron.mtconnect;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import javax.xml.namespace.QName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HeaderTest {
  @ParameterizedTest
  @ValueSource(
      strings = {
        "0000-01-01T00:00:00Z",
        "0000-02-29T12:34:56Z",
        "1900-02-28T23:59:59Z",
        "1969-12-31T23:59:59Z",
        "1970-01-01T00:00:00Z",
        "1999-12-31T23:59:59.9Z",
        "2000-02-29T00:00:00.12Z",
        "2000-03-01T00:00:00.123Z",
        "2024-02-29T23:59:59.1234Z",
        "2025-01-31T01:02:03.12345Z",
        "2025-04-30T04:05:06.123456Z",
        "2025-07-31T07:08:09.1234567Z",
        "2025-11-30T10:11:12.12345678Z",
        "2025-12-31T23:59:59.123456789Z",
        "2400-02-29T15:30:45.000000001Z",
        "9999-12-31T23:59:59.999999999Z",
        "2025-01-02T03:04:05+02:00",
        "2025-01-02T03:04:05.5-05:30",
        "2025-01-02T03:04:05+00:00",
        "2025-01-01T24:00:00Z",
        "2025-01-01T00:00:00.Z"
      })
  void timestampsMatchInstantParse(String text) throws MtConnectParseException {
    assertEquals(Instant.parse(text), Header.timestamp(text));
  }

  @Test
  void everyMonthBoundaryMatchesJavaTime() throws MtConnectParseException {
    for (int year : new int[] {1900, 1970, 2000, 2024, 2025, 2100}) {
      for (int month = 1; month <= 12; month++) {
        LocalDate first = LocalDate.of(year, month, 1);
        LocalDate last = first.withDayOfMonth(first.lengthOfMonth());
        String firstIso = "%04d-%02d-%02dT00:00:00Z".formatted(year, month, 1);
        String lastIso = "%04d-%02d-%02dT23:59:59.5Z".formatted(year, month, last.getDayOfMonth());
        assertEquals(Instant.parse(firstIso), Header.timestamp(firstIso));
        assertEquals(Instant.parse(lastIso), Header.timestamp(lastIso));
      }
    }
  }

  @Test
  void subnanosecondFractionsTruncateCleanly() throws MtConnectParseException {
    assertEquals(
        Instant.parse("2025-06-15T12:30:45.123456789Z"),
        Header.timestamp("2025-06-15T12:30:45.123456789999999Z"));
    assertEquals(
        Instant.parse("2025-06-15T12:30:45Z"), Header.timestamp("2025-06-15T12:30:45.0000000009Z"));
    assertEquals(
        Instant.parse("2025-01-02T01:04:05.123456789Z"),
        Header.timestamp("2025-01-02T03:04:05.123456789999+02:00"));
    assertNull(Header.timestamp(null));
    assertNull(Header.timestamp(""));
    assertNull(Header.timestamp("   "));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "2025-02-29T00:00:00Z",
        "1900-02-29T00:00:00Z",
        "2100-02-29T00:00:00Z",
        "2025-04-31T00:00:00Z",
        "2025-00-01T00:00:00Z",
        "2025-13-01T00:00:00Z",
        "2025-01-00T00:00:00Z",
        "2025-01-32T00:00:00Z",
        "2025-01-01T24:01:00Z",
        "2025-01-01T25:00:00Z",
        "2025-01-01T00:60:00Z",
        "2025-01-01T00:00:60Z",
        "2025-01-01T00:00:00.12aZ",
        "2025-01-01T00:00:00.123456789aZ",
        " 2025-01-01T00:00:00Z",
        "2025-01-01T00:00:00Z ",
        "not-a-timestamp"
      })
  void invalidTimestampsAreRejected(String text) {
    assertThrows(MtConnectParseException.class, () -> Header.timestamp(text), text);
  }

  @Test
  void unsignedUInt64Boundaries() throws MtConnectParseException {
    assertNull(Header.unsigned(null, "sequence"));
    assertEquals(BigInteger.ZERO, Header.unsigned("0", "sequence"));
    assertEquals(BigInteger.ONE, Header.unsigned("1", "sequence"));
    assertEquals(
        new BigInteger("999999999999999999"), Header.unsigned("999999999999999999", "sequence"));
    assertEquals(
        BigInteger.valueOf(Long.MAX_VALUE), Header.unsigned("9223372036854775807", "sequence"));
    assertEquals(
        new BigInteger("9223372036854775808"), Header.unsigned("9223372036854775808", "sequence"));
    assertEquals(
        BigInteger.valueOf(Long.MAX_VALUE), Header.unsigned("09223372036854775807", "sequence"));
    assertEquals(
        new BigInteger("9223372036854775808"), Header.unsigned("09223372036854775808", "sequence"));
    assertEquals(
        new BigInteger("18446744073709551614"),
        Header.unsigned("18446744073709551614", "sequence"));
    assertEquals(
        new BigInteger("18446744073709551615"),
        Header.unsigned("18446744073709551615", "sequence"));
    assertEquals(BigInteger.ZERO, Header.unsigned("00000000000000000000", "sequence"));

    for (String invalid :
        List.of(
            "",
            "-1",
            "+1",
            "18446744073709551616",
            "18446744073709551620",
            "99999999999999999999",
            "000000000000000000001",
            "123a",
            "123 ")) {
      assertThrows(
          MtConnectParseException.class, () -> Header.unsigned(invalid, "sequence"), invalid);
    }
  }

  @Test
  void validationFlagTriState() throws MtConnectParseException {
    var absent = Header.read(headerElement(Map.of(new QName("instanceId"), "1")));
    assertNull(absent.validation());

    var truthy =
        Header.read(
            headerElement(Map.of(new QName("instanceId"), "1", new QName("validation"), "1")));
    assertEquals(Boolean.TRUE, truthy.validation());

    var trueWord =
        Header.read(
            headerElement(Map.of(new QName("instanceId"), "1", new QName("validation"), "true")));
    assertEquals(Boolean.TRUE, trueWord.validation());

    var falsy =
        Header.read(
            headerElement(Map.of(new QName("instanceId"), "1", new QName("validation"), "0")));
    assertEquals(Boolean.FALSE, falsy.validation());
  }

  private static XmlElement headerElement(Map<QName, String> attributes) {
    return new XmlElement(new QName("Header"), attributes, Map.of(), List.of(""), List.of());
  }
}
