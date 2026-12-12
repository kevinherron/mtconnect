package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import javax.xml.namespace.QName;
import org.junit.jupiter.api.Test;

class ObservationTest {
  @Test
  void seriesUsesLastTimestampAndObservationRateOverride() throws IOException {
    var declaration = declaration("sampleRate='20'");
    var series = series("sampleCount='4' sampleRate='3'").timeSeries(declaration);
    assertInstanceOf(RandomAccess.class, series);
    var last = Instant.parse(TIME);
    assertEquals(4, series.size());
    assertEquals(new Observation.Point(last.minusSeconds(1), 0), series.get(0));
    assertEquals(new Observation.Point(last.minusNanos(666666667), 1), series.get(1));
    assertEquals(new Observation.Point(last.minusNanos(333333333), 2), series.get(2));
    assertEquals(new Observation.Point(last, 3), series.get(3));

    var fallback = series("sampleCount='4'").timeSeries(declaration);
    assertEquals(last.minusMillis(150), fallback.get(0).timestamp());
    assertThrows(
        IllegalArgumentException.class, () -> series("sampleCount='3'").timeSeries(declaration));
    assertThrows(
        IllegalArgumentException.class,
        () -> series("sampleCount='1000000000'").timeSeries(declaration));
    assertThrows(
        IllegalArgumentException.class,
        () -> series("sampleCount='4' sampleRate='NaN'").timeSeries(declaration));
    assertThrows(
        IllegalArgumentException.class,
        () -> series("sampleCount='4'").timeSeries(declaration("")));
  }

  @Test
  void numbersDecodesScalarsVectorsInfinityAndWhitespaceDelimiters() throws IOException {
    var scalar = sample("Position", "  -42.5  ");
    assertArrayEquals(new double[] {-42.5}, scalar.numbers());

    var inf = sample("Position", "INF");
    assertArrayEquals(new double[] {Double.POSITIVE_INFINITY}, inf.numbers());

    var negInf = sample("Position", "-INF");
    assertArrayEquals(new double[] {Double.NEGATIVE_INFINITY}, negInf.numbers());

    var vector = sample("PathPosition", "\t1.25\n-INF\r INF 0.5\t");
    assertArrayEquals(
        new double[] {1.25, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, 0.5},
        vector.numbers());

    var formFeed =
        new Observation(
            "u",
            "d",
            "SAMPLE",
            "x",
            BigInteger.ONE,
            Instant.parse(TIME),
            new XmlElement(
                new QName("PathPosition"), Map.of(), Map.of(), List.of("\f1.5\f2.5\f"), List.of()));
    assertArrayEquals(new double[] {1.5, 2.5}, formFeed.numbers());

    assertThrows(NumberFormatException.class, () -> sample("Position", " \t\n\r ").numbers());
    assertThrows(NumberFormatException.class, () -> sample("Position", "1.0 bad 2.0").numbers());
  }

  @Test
  void unavailableDetectsTextSegmentsAttributesAndConditionLevel() throws IOException {
    assertTrue(sample("Position", "UNAVAILABLE").unavailable());
    assertTrue(sample("Position", " \t UNAVAILABLE \n ").unavailable());
    assertFalse(sample("Position", "UNAVAILABLE2").unavailable());
    assertFalse(sample("Position", "UNAVAIL ABLE").unavailable());
    assertFalse(sample("Position", "10").unavailable());

    String dataSetWithWhitespace =
        "<Events><VariableDataSet dataItemId='ds' sequence='1' timestamp='%s'>\n  <Entry key='a'>1</Entry>\n  <Entry key='b'>2</Entry>\n</VariableDataSet></Events>"
            .formatted(TIME);
    var dataSetObs = ((Streams) decode(streams(2, 1, dataSetWithWhitespace))).observations().get(0);
    assertFalse(dataSetObs.unavailable());
    assertEquals(2, dataSetObs.entries().size());
    assertThrows(UnsupportedOperationException.class, () -> dataSetObs.entries().clear());

    String flagUnavailable =
        "<Events><VariableDataSet dataItemId='ds' sequence='1' timestamp='%s' isUnavailable='1'/></Events>"
            .formatted(TIME);
    assertTrue(
        ((Streams) decode(streams(2, 1, flagUnavailable))).observations().get(0).unavailable());

    String mixedUnavailable =
        "<Events><Message dataItemId='m' sequence='1' timestamp='%s'> UNA<v:Tag xmlns:v='urn:v'/>VAILABLE </Message></Events>"
            .formatted(TIME);
    assertTrue(
        ((Streams) decode(streams(2, 1, mixedUnavailable))).observations().get(0).unavailable());
  }

  @Test
  void legacySubnanosecondPrecisionPreservesLexicalValue() throws IOException {
    String time = "2020-02-03T04:05:06.123456789001Z";
    var value =
        ((Streams) decode(page(2, 1, position(1).replace(TIME, time)))).observations().get(0);
    assertEquals(Instant.parse("2020-02-03T04:05:06.123456789Z"), value.timestamp());
    assertEquals(time, value.element().attribute("timestamp"));
  }

  @Test
  void assetNotificationsIdentifyLiveAndRemovedAssets() throws IOException {
    for (String type : List.of("AssetAdded", "AssetChanged", "AssetRemoved")) {
      String events =
          "<Events><%1$s sequence='1' dataItemId='asset' timestamp='%2$s' assetType='File'>  f1  </%1$s></Events>"
              .formatted(type, TIME);
      var event = ((Streams) decode(streams(2, 1, events))).observations().get(0);
      assertEquals("f1", event.assetId());

      var blank =
          ((Streams) decode(streams(2, 1, events.replace("  f1  ", "   ")))).observations().get(0);
      assertNull(blank.assetId());

      var missing =
          ((Streams) decode(streams(2, 1, events.replace("  f1  ", "UNAVAILABLE"))))
              .observations()
              .get(0);
      assertNull(missing.assetId());
    }

    String nonAsset =
        "<Events><Execution sequence='1' dataItemId='exec' timestamp='%s'>ACTIVE</Execution></Events>"
            .formatted(TIME);
    assertNull(((Streams) decode(streams(2, 1, nonAsset))).observations().get(0).assetId());
  }

  private static Observation sample(String type, String body) throws IOException {
    String xml =
        "<%1$s sequence='1' dataItemId='x' timestamp='%2$s'>%3$s</%1$s>"
            .formatted(type, TIME, body);
    return ((Streams) decode(page(2, 1, xml))).observations().get(0);
  }

  private static Observation series(String attributes) throws IOException {
    String sample =
        "<PositionTimeSeries sequence='1' dataItemId='x' timestamp='%s' %s>0 1 2 3</PositionTimeSeries>"
            .formatted(TIME, attributes);
    return ((Streams) decode(page(2, 1, sample))).observations().get(0);
  }

  private static DataItem declaration(String attributes) throws IOException {
    String probe =
        PROBE.replace("<DataItem ", "<DataItem representation='TIME_SERIES' " + attributes + " ");
    return ((Devices) decode(probe)).devices().get(0).dataItems().get(0);
  }
}
