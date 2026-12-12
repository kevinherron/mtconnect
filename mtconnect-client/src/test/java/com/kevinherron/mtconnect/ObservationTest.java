package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ObservationTest {
  @Test
  void seriesUsesLastTimestampAndObservationRateOverride() throws IOException {
    var declaration = declaration("sampleRate='20'");
    var series = series("sampleCount='4' sampleRate='3'").timeSeries(declaration);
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
        () -> series("sampleCount='4' sampleRate='NaN'").timeSeries(declaration));
    assertThrows(
        IllegalArgumentException.class,
        () -> series("sampleCount='4'").timeSeries(declaration("")));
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
          "<Events><%1$s sequence='1' dataItemId='asset' timestamp='%2$s' assetType='File'>f1</%1$s></Events>"
              .formatted(type, TIME);
      var event = ((Streams) decode(streams(2, 1, events))).observations().get(0);
      assertEquals("f1", event.assetId());
      var missing =
          ((Streams) decode(streams(2, 1, events.replace("f1", "UNAVAILABLE"))))
              .observations()
              .get(0);
      assertNull(missing.assetId());
    }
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
