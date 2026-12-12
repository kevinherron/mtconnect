import com.kevinherron.mtconnect.AgentException;
import com.kevinherron.mtconnect.DataItem;
import com.kevinherron.mtconnect.MtConnectClient;
import com.kevinherron.mtconnect.Observation;
import com.kevinherron.mtconnect.Query;
import com.kevinherron.mtconnect.Streams;
import java.math.BigInteger;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Java 17 source launcher. Independently exercise the standalone client's HTTP and XML APIs. */
public class NativeClient {
  public static void main(String[] args) throws Exception {
    if (args.length == 0 || args.length % 3 != 0) {
      throw new IllegalArgumentException("Expected one or more URL SCHEMA DEVICE triples");
    }
    for (int i = 0; i < args.length; i += 3) {
      verify(URI.create(args[i]), args[i + 1], args[i + 2]);
    }
  }

  private static void verify(URI base, String schema, String name) throws Exception {
    try (var client = MtConnectClient.builder(base).timeout(Duration.ofSeconds(8)).build()) {
      var probe = client.probe();
      check(schema.equals(probe.schemaVersion()), "Unexpected namespace at " + base);
      var device =
          probe.devices().stream().filter(d -> name.equals(d.name())).findFirst().orElseThrow();
      var items =
          device
              .walk()
              .flatMap(c -> c.dataItems().stream())
              .collect(Collectors.toMap(DataItem::id, Function.identity()));

      var current = client.current(Query.empty().device(name));
      for (var observation : current.observations()) {
        check(device.uuid().equals(observation.deviceUuid()), "Unexpected device " + observation);
        check(items.containsKey(observation.dataItemId()), "Missing declaration " + observation);
      }
      verifySeries(current, items);

      var selection = Query.empty().path("//DataItem[@id='voltage']");
      var filtered = client.current(selection).observations();
      check(filtered.size() == 1 && filtered.get(0).dataItemId().equals("voltage"), "XPath filter");

      var from = current.header().lastSequence().subtract(BigInteger.valueOf(3));
      var page = client.sample(from, 4);
      checkPage(page, from, 4);
      var query = Query.empty().from(from).count(2).interval(Duration.ofMillis(100));
      try (var stream = client.streamSample(query)) {
        checkPage(stream.read(), from, 2);
        checkPage(stream.read(), from.add(BigInteger.TWO), 2);
      }

      var assets = client.assets().assets();
      for (var asset : assets) {
        var result = client.assets(Query.empty().assetIds(asset.id())).assets();
        check(result.size() == 1 && result.get(0).id().equals(asset.id()), "Asset lookup failed");
      }

      try {
        client.sample(BigInteger.ZERO, 1);
        throw new AssertionError("Expected an OUT_OF_RANGE error at " + base);
      } catch (AgentException e) {
        check(e.statusCode() == 400 && e.errors() != null, base + " " + e);
        var error = e.errors().errors().get(0);
        check(
            "OUT_OF_RANGE".equals(error.code()) && error.message().contains("from"),
            error.toString());
      }
      System.out.printf(
          "%s %s OK (%d items, %d assets)%n", name, schema, items.size(), assets.size());
    }
  }

  private static void verifySeries(Streams current, Map<String, DataItem> items) {
    Observation series =
        current.observations().stream()
            .filter(o -> "current".equals(o.dataItemId()))
            .findFirst()
            .orElseThrow();
    var points = series.timeSeries(items.get("current"));
    check(points.size() == 3, "Expected three current readings");
    check(points.get(0).timestamp().equals(series.timestamp().minusMillis(20)), "First timestamp");
    check(points.get(2).timestamp().equals(series.timestamp()), "Final timestamp");
    check(points.get(2).value() == 2.2, "Unexpected current value");
  }

  private static void checkPage(Streams page, BigInteger first, int count) {
    check(page.observations().size() == count, "Unexpected page size at " + first);
    for (var observation : page.observations()) {
      check(first.equals(observation.sequence()), "Sequence discontinuity at " + first);
      first = first.add(BigInteger.ONE);
    }
    check(first.equals(page.header().nextSequence()), "Unexpected nextSequence");
  }

  private static void check(boolean valid, String message) {
    if (!valid) throw new AssertionError(message);
  }
}
