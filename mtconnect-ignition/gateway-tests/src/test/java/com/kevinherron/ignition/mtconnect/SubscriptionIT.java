package com.kevinherron.ignition.mtconnect;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ulong;
import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.List;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.DataChangeTrigger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.structured.DataChangeFilter;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;

class SubscriptionIT extends GatewayTest {
  @Test
  void twoSessionsReceiveOrderedChangesWithIndependentFiltersAndQuality() throws Exception {
    var source = mill.machine("subscribers");
    gateway.create("Shared", source.url());
    gateway.awaitStatus("Shared", "Connected");
    var position = ua.id("agent/Shared/device/mill-01/item/xpos");
    var cursor = ua.id("agent/Shared/property/NextSequence");
    var filter = new DataChangeFilter(DataChangeTrigger.StatusValueTimestamp, uint(0), 0.0);
    try (var other = Ua.connect(gateway);
        var changes = ua.watch(position, 0);
        var periodic = other.watch(position, 250);
        var timestamp = other.watch(position, 0, filter);
        var sequence = ua.watch(cursor, 0)) {
      assertEquals(0.0, changes.item.getRevisedSamplingInterval().orElseThrow());
      assertTrue(periodic.item.getRevisedSamplingInterval().orElseThrow() > 0);
      var subscribers = List.of(changes, periodic, timestamp);
      for (var watch : subscribers) expect(watch.next(), 125.25, source.sourceTime());
      assertEquals(ulong(source.sequence()), sequence.next().value().value());
      source.position("125.25");
      expect(timestamp.next(), 125.25, source.sourceTime());
      sequence.good(ulong(source.sequence()));

      for (String value : List.of("73.5", "UNAVAILABLE", "unparseable", "82.25")) {
        source.position(value);
        long code =
            switch (value) {
              case "UNAVAILABLE" -> StatusCodes.Bad_NotConnected;
              case "unparseable" -> StatusCodes.Bad_DecodingError;
              default -> 0L;
            };
        for (var watch : subscribers) {
          var update = watch.next();
          if (code == 0) expect(update, Double.valueOf(value), source.sourceTime());
          else {
            assertEquals(code, update.statusCode().value(), update::toString);
            assertNull(update.value().value(), update::toString);
            assertEquals(new DateTime(source.sourceTime()), update.sourceTime());
          }
        }
        assertEquals(code, ua.value(position).statusCode().value());
        assertEquals(true, ua.read(ua.id("agent/Shared/property/Connected")));
        sequence.good(ulong(source.sequence()));
      }
    }
  }

  @Test
  void zeroIntervalPreservesTimeSeriesBurstsAndPeriodicSamplingSeesTheFinalPoint()
      throws Exception {
    var source = mill.machine("points");
    gateway.create("Points", source.url());
    gateway.awaitStatus("Points", "Connected");
    var series = ua.id("agent/Points/device/mill-01/item/series");
    try (var changes = ua.watch(series, 0);
        var periodic = ua.watch(series, 250)) {
      expect(changes.next(), 42.75, source.sourceTime());
      expect(periodic.next(), 42.75, source.sourceTime());
      for (String burst : List.of("40 40.5 41", "42.75 39 42.25")) {
        long start = source.sequence();
        source.series(burst);
        var sample = source.xml("sample?from=" + start + "&count=1");
        var row = (Element) sample.getElementsByTagNameNS("*", "TemperatureTimeSeries").item(0);
        var points = row.getTextContent().split(" ");
        double rate = Double.parseDouble(row.getAttribute("sampleRate"));
        Instant end = Instant.parse(row.getAttribute("timestamp"));
        for (int i = 0; i < points.length; i++) {
          var time = end.minusNanos(Math.round((points.length - i - 1) * 1e9 / rate));
          expect(changes.next(), Double.valueOf(points[i]), time);
        }
        double last = Double.parseDouble(points[points.length - 1]);
        expect(periodic.good(last), last, end);
        expect(ua.value(series), last, end);
        assertEquals(rate, ua.read(ua.child(series, "SampleRate")));
        assertEquals(
            Double.parseDouble(row.getAttribute("duration")) * 1000,
            ua.read(ua.child(series, "Duration")));
      }
    }
  }

  @Test
  void changesTheSamplingModeInPlaceAndReportsTheLatestPointOnReenable() throws Exception {
    var source = mill.machine("sampling");
    gateway.create("Sampling", source.url());
    gateway.awaitStatus("Sampling", "Connected");
    var series = ua.id("agent/Sampling/device/mill-01/item/series");
    try (var watch = ua.watch(series, 0)) {
      var id = watch.item.getMonitoredItemId().orElseThrow();
      expect(watch.next(), 42.75, source.sourceTime());
      watch.interval(250);
      source.series("20 21 22");
      expect(watch.good(22.0), 22.0, source.sourceTime());
      watch.interval(0);
      watch.mode(MonitoringMode.Disabled);
      source.series("23 24 25");
      eventually(() -> assertEquals(25.0, ua.read(series)));
      watch.mode(MonitoringMode.Reporting);
      // No stale points from the disabled period. Resume event-driven sampling on the same item.
      expect(watch.next(), 25.0, source.sourceTime());
      source.series("26 27 28");
      for (int i = 0; i < 3; i++)
        expect(watch.next(), 26.0 + i, source.sourceTime().minusMillis((2 - i) * 10));
      assertEquals(id, watch.item.getMonitoredItemId().orElseThrow());
    }
  }

  @Test
  void partCounterResetSignalsTheReasonAndTheChangeOfSemantics() throws Exception {
    var source = mill.machine("reset");
    gateway.create("Reset", source.url());
    gateway.awaitStatus("Reset", "Connected");
    var count = ua.id("agent/Reset/device/mill-01/item/count");
    try (var changes = ua.watch(count, 0)) {
      expect(changes.next(), 148, source.sourceTime());
      for (String action : List.of("warning", "fault", "clear", "reset")) source.step(action);
      var value = changes.next();
      assertEquals(0, value.value().value());
      assertEquals(0x4000L, value.statusCode().value(), "SemanticsChanged");
      assertEquals(new DateTime(source.sourceTime()), value.sourceTime());
      assertEquals(7, ua.read(ua.child(count, "ResetTriggeredReason")), "SHIFT");
    }
  }

  private static void expect(DataValue update, Object value, Instant timestamp) {
    assertEquals(StatusCode.GOOD, update.statusCode(), update::toString);
    assertEquals(value, update.value().value(), update::toString);
    assertEquals(new DateTime(timestamp), update.sourceTime(), update::toString);
  }
}
