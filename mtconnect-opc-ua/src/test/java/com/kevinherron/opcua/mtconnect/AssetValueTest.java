package com.kevinherron.opcua.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.List;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.junit.jupiter.api.Test;

class AssetValueTest {
  private static final DateTime SOURCE_TIME = new DateTime(Instant.parse("2026-01-02T03:04:05Z"));
  private static final DateTime SERVER_TIME = new DateTime(Instant.parse("2026-01-02T03:04:06Z"));

  @Test
  void acceptsValidDecimalFormsAndRejectsNonDecimalOrNonFiniteNumbers() {
    for (String valid :
        List.of(
            "0",
            "-0",
            "+0",
            "42",
            "+42",
            "-42",
            "0.5",
            ".5",
            "+.5",
            "-.5",
            "5.",
            "+5.",
            "-5.",
            "123.456",
            "1e5",
            "1E5",
            "1e+5",
            "1E-5",
            "1.e5",
            ".5e-3",
            "0.00e+00",
            "1e-999")) {
      assertTrue(AssetValue.isDecimal(valid), valid);
      double parsed = AssetValue.number(valid);
      assertEquals(Double.parseDouble(valid), parsed, valid);

      DataValue decoded = AssetValue.NUMBER.decode("  " + valid + "\t", SOURCE_TIME, SERVER_TIME);
      assertTrue(decoded.statusCode().isGood(), valid);
      assertEquals(parsed, decoded.value().value(), valid);
      assertEquals(SOURCE_TIME, decoded.sourceTime());
      assertEquals(SERVER_TIME, decoded.serverTime());
    }

    for (String invalid :
        List.of(
            "",
            "+",
            "-",
            ".",
            "+.",
            "-.",
            "1.2.3",
            "e5",
            "E5",
            "+e5",
            "1e",
            "1e+",
            "1e-",
            "1e5.2",
            "1e5e5",
            "NaN",
            "Infinity",
            "-Infinity",
            "Inf",
            "-Inf",
            "0x1.0p0",
            "0X1p1",
            "1.0d",
            "1.0f",
            "1_000",
            " 1.0",
            "1.0 ",
            "\u0661\u0662")) {
      assertFalse(AssetValue.isDecimal(invalid), invalid);
      assertThrows(NumberFormatException.class, () -> AssetValue.number(invalid), invalid);
    }

    // Grammar-valid overflow values must still fail the finiteness check.
    for (String overflow : List.of("1e999", "-1e999")) {
      assertTrue(AssetValue.isDecimal(overflow), overflow);
      assertThrows(NumberFormatException.class, () -> AssetValue.number(overflow), overflow);
      DataValue decoded = AssetValue.NUMBER.decode(overflow, SOURCE_TIME, SERVER_TIME);
      assertEquals(StatusCodes.Bad_DecodingError, decoded.statusCode().value(), overflow);
      assertNull(decoded.value().value());
      assertEquals(SERVER_TIME, decoded.serverTime());
    }

    DataValue blank = AssetValue.NUMBER.decode("   \t\n ", SOURCE_TIME, SERVER_TIME);
    assertEquals(StatusCodes.Bad_NoData, blank.statusCode().value());
    assertNull(blank.value().value());
    assertEquals(SOURCE_TIME, blank.sourceTime());
    assertEquals(SERVER_TIME, blank.serverTime());
  }

  @Test
  void parsesDimensionsUpToThreeElementsWithAsciiWhitespaceAndRejectsInvalidInputs() {
    DataValue one = AssetValue.DIMENSION.decode(" 4.5 ", SOURCE_TIME, SERVER_TIME);
    assertTrue(one.statusCode().isGood());
    assertArrayEquals(new Double[] {4.5}, (Double[]) one.value().value());
    assertEquals(SERVER_TIME, one.serverTime());

    DataValue two = AssetValue.DIMENSION.decode("-1.25\t+.5", SOURCE_TIME, SERVER_TIME);
    assertTrue(two.statusCode().isGood());
    assertArrayEquals(new Double[] {-1.25, 0.5}, (Double[]) two.value().value());

    DataValue three =
        AssetValue.DIMENSION.decode("  1.\t\n\u000B\f\r.5   2e2  ", SOURCE_TIME, SERVER_TIME);
    assertTrue(three.statusCode().isGood());
    assertArrayEquals(new Double[] {1.0, 0.5, 200.0}, (Double[]) three.value().value());

    for (String invalid :
        List.of("1 2 3 4", "1 2 3 4 5", "1 NaN 3", "1 0x1p0", "1 2 1e999", "1\u00A02")) {
      DataValue decoded = AssetValue.DIMENSION.decode(invalid, SOURCE_TIME, SERVER_TIME);
      assertEquals(StatusCodes.Bad_DecodingError, decoded.statusCode().value(), invalid);
      assertNull(decoded.value().value());
    }

    DataValue empty = AssetValue.DIMENSION.decode("  ", SOURCE_TIME, SERVER_TIME);
    assertEquals(StatusCodes.Bad_NoData, empty.statusCode().value());
  }

  @Test
  void parsesCommaSeparatedStringsPreservingEmptySegmentsAndStrippingEachEntry() {
    assertArrayEquals(
        new String[] {"Acme"},
        (String[]) AssetValue.STRINGS.decode("  Acme  ", SOURCE_TIME, SERVER_TIME).value().value());
    assertArrayEquals(
        new String[] {"Acme", "XYZ"},
        (String[])
            AssetValue.STRINGS.decode(" Acme ,  XYZ ", SOURCE_TIME, SERVER_TIME).value().value());
    assertArrayEquals(
        new String[] {"", ""},
        (String[]) AssetValue.STRINGS.decode(",", SOURCE_TIME, SERVER_TIME).value().value());
    assertArrayEquals(
        new String[] {"", "", ""},
        (String[]) AssetValue.STRINGS.decode(",,", SOURCE_TIME, SERVER_TIME).value().value());
    assertArrayEquals(
        new String[] {"a", ""},
        (String[]) AssetValue.STRINGS.decode("a,", SOURCE_TIME, SERVER_TIME).value().value());
    assertArrayEquals(
        new String[] {"", "a"},
        (String[]) AssetValue.STRINGS.decode(",a", SOURCE_TIME, SERVER_TIME).value().value());
    assertArrayEquals(
        new String[] {"a", "", "b"},
        (String[]) AssetValue.STRINGS.decode("a, ,b", SOURCE_TIME, SERVER_TIME).value().value());
    assertArrayEquals(
        new String[] {"a", "b", "c"},
        (String[])
            AssetValue.STRINGS
                .decode("a,\u2003b\u3000,c", SOURCE_TIME, SERVER_TIME)
                .value()
                .value());

    DataValue empty = AssetValue.STRINGS.decode("", SOURCE_TIME, SERVER_TIME);
    assertEquals(StatusCodes.Bad_NoData, empty.statusCode().value());
  }

  @Test
  void decodesOtherKindsAndSupportsTwoArgOverload() {
    DataValue flag = AssetValue.FLAG.decode("1", SOURCE_TIME);
    assertTrue(flag.statusCode().isGood());
    assertEquals(true, flag.value().value());
    assertEquals(SOURCE_TIME, flag.sourceTime());
    assertNotNull(flag.serverTime());

    assertEquals(42, AssetValue.INTEGER.decode("42", SOURCE_TIME, SERVER_TIME).value().value());
    assertEquals(uint(7), AssetValue.COUNT.decode("7", SOURCE_TIME, SERVER_TIME).value().value());
    assertEquals(
        ulong(8_000_000_000L),
        AssetValue.SIZE.decode("8000000000", SOURCE_TIME, SERVER_TIME).value().value());
    assertEquals(
        new DateTime(Instant.parse("2026-01-01T00:00:00Z")),
        AssetValue.TIME.decode("2026-01-01", SOURCE_TIME, SERVER_TIME).value().value());
    assertEquals(
        "raw text", AssetValue.TEXT.decode("raw text", SOURCE_TIME, SERVER_TIME).value().value());
  }
}
