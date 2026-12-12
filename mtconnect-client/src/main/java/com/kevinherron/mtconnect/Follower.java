package com.kevinherron.mtconnect;

import java.io.IOException;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

final class Follower implements AgentSubscription {
  private static final int PAGE_SIZE = 1024;

  private final MtConnectClient client;
  private final Duration interval;
  private final Duration heartbeat;
  private final long probeNanos;
  private final AgentListener listener;
  private final Thread worker;

  private volatile boolean closed;
  private long lastProbe;
  private Instant modelChangeTime;
  private long backoffMillis = 250;

  Follower(
      MtConnectClient client,
      Duration interval,
      Duration heartbeat,
      Duration probe,
      AgentListener listener) {
    this.client = client;
    this.interval = interval;
    this.heartbeat = heartbeat;
    this.probeNanos = probe.toNanos();
    if ((heartbeat == null && interval.toMillis() < 1) || probeNanos < 1) {
      throw new IllegalArgumentException("Invalid polling interval");
    }

    this.listener = Objects.requireNonNull(listener);
    worker = new Thread(this::run, "mtconnect-follow");
    worker.setDaemon(true);
  }

  void start() {
    worker.start();
  }

  @Override
  public void close() {
    closed = true;
    worker.interrupt();
    client.cancelRequests(worker);
  }

  private void run() {
    try {
      while (!closed) {
        try {
          synchronize();
        } catch (IOException e) {
          if (closed) {
            return;
          }
          listener.onFailure(e);
          Thread.sleep(backoffMillis);
          backoffMillis = Math.min(30000, backoffMillis * 2);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      client.release(this);
    }
  }

  private void synchronize() throws IOException, InterruptedException {
    var model = client.probe();
    lastProbe = System.nanoTime();
    modelChangeTime = model.header().deviceModelChangeTime();

    var current = client.current();
    Header header = current.header();
    checkModel(model.header(), header);
    verifySnapshot(current);

    int count = header.bufferSize() == null ? 100 : (int) Math.min(PAGE_SIZE, header.bufferSize());
    if (count < 1) {
      throw new ContinuityException("Empty observation buffer");
    }

    if (closed) {
      return;
    }
    listener.onModel(model);
    if (closed) {
      return;
    }
    listener.onCurrent(current);
    if (closed) {
      return;
    }

    if (heartbeat == null) {
      poll(model, header, count);
    } else {
      var query =
          Query.empty()
              .from(header.nextSequence())
              .count(count)
              .interval(interval)
              .heartbeat(heartbeat);
      try (var stream = client.streamSample(query)) {
        while (!closed) {
          header = deliver(model, header, stream.read(), false);
        }
      }
    }
  }

  private void poll(Devices model, Header header, int count)
      throws IOException, InterruptedException {
    boolean caughtUp = true;
    boolean overlap = false;
    while (!closed) {
      if (caughtUp) {
        Thread.sleep(interval.toMillis());
      }
      BigInteger next = header.nextSequence();
      BigInteger from = overlap ? next.subtract(BigInteger.ONE) : next;

      Streams sample;
      try {
        sample = client.sample(from, count);
      } catch (AgentException e) {
        // Strict agents reject lastSequence + 1 while idle. Retry with one known observation,
        // and only accept this workaround if the agent actually returns that sequence.
        if (!overlap && count > 1 && next.compareTo(BigInteger.ONE) > 0 && outOfRange(e)) {
          overlap = true;
          caughtUp = false;
          continue;
        }
        throw e;
      }

      header = deliver(model, header, sample, overlap);
      caughtUp =
          header.nextSequence().equals(next)
              || header.lastSequence() == null
              || header.nextSequence().compareTo(header.lastSequence()) > 0;
    }
  }

  private Header deliver(Devices model, Header previous, Streams sample, boolean overlap)
      throws IOException {
    Header header = sample.header();
    checkModel(previous, header);
    BigInteger next = previous.nextSequence();
    BigInteger from = overlap ? next.subtract(BigInteger.ONE) : next;
    verifyWindow(from, sample);

    if (overlap) {
      var values = sample.observations();
      if (values.isEmpty()) {
        throw new ContinuityException("Expected overlap observation " + from);
      }
      sample = new Streams(header, values.subList(1, values.size()), sample.element());
    }

    // A heartbeat cannot leave unfiltered observations pending indefinitely.
    if (sample.observations().isEmpty()
        && header.lastSequence() != null
        && next.compareTo(header.lastSequence()) <= 0) {
      throw new ContinuityException("No progress with buffered observations at " + next);
    }

    boolean legacyRefresh =
        header.deviceModelChangeTime() == null && System.nanoTime() - lastProbe >= probeNanos;
    if (legacyRefresh || hasModelChange(sample.observations())) {
      var fresh = client.probe();
      checkModel(model.header(), fresh.header());
      if (!model.devices().equals(fresh.devices())) {
        throw new ContinuityException("Probe model changed");
      }
      lastProbe = System.nanoTime();
    }

    if (!closed) {
      listener.onSample(sample);
      backoffMillis = 250;
    }
    return header;
  }

  private static boolean hasModelChange(List<Observation> observations) {
    for (int i = 0; i < observations.size(); i++) {
      if (reportsModelChange(observations.get(i))) {
        return true;
      }
    }
    return false;
  }

  private static boolean reportsModelChange(Observation observation) {
    return switch (observation.type()) {
      case "DeviceAdded", "DeviceChanged", "DeviceRemoved" ->
          observation.category().equals("EVENT") && !observation.unavailable();
      default -> false;
    };
  }

  private static boolean outOfRange(AgentException e) {
    if (e.errors() == null) {
      return false;
    }
    List<Errors.Problem> problems = e.errors().errors();
    for (int i = 0; i < problems.size(); i++) {
      if ("OUT_OF_RANGE".equals(problems.get(i).code())) {
        return true;
      }
    }
    return false;
  }

  private void checkModel(Header old, Header fresh) throws ContinuityException {
    if (!old.instanceId().equals(fresh.instanceId())) {
      throw new ContinuityException(
          "Agent instance changed from " + old.instanceId() + " to " + fresh.instanceId());
    }
    // Some agents omit the model timestamp on a heartbeat. Retain the last advertised value.
    if (fresh.deviceModelChangeTime() != null) {
      if (modelChangeTime != null && !modelChangeTime.equals(fresh.deviceModelChangeTime())) {
        throw new ContinuityException("Device model changed");
      }
      modelChangeTime = fresh.deviceModelChangeTime();
    }
  }

  private static void verifySnapshot(Streams current) throws ContinuityException {
    Header header = current.header();
    BigInteger next = header.nextSequence();
    if (header.lastSequence() != null && !next.equals(header.lastSequence().add(BigInteger.ONE))) {
      throw new ContinuityException("Current cursor does not follow lastSequence");
    }
    if (header.firstSequence() != null && next.compareTo(header.firstSequence()) < 0) {
      throw new ContinuityException("Current cursor precedes firstSequence");
    }

    // A retained current value can predate the buffer, but cannot be at or beyond its cursor.
    var values = current.observations();
    if (!values.isEmpty() && values.get(values.size() - 1).sequence().compareTo(next) >= 0) {
      throw new ContinuityException("Current observation at or beyond nextSequence");
    }
  }

  // Follow requests are never filtered. Sequence gaps in an arbitrary XPath selection are legal.
  static void verifyWindow(BigInteger from, Streams sample) throws ContinuityException {
    Header header = sample.header();
    if (header.firstSequence() != null && from.compareTo(header.firstSequence()) < 0) {
      throw new ContinuityException(
          "Buffer overrun at " + from + ", firstSequence=" + header.firstSequence());
    }

    List<Observation> observations = sample.observations();
    int count = observations.size();
    if (from.bitLength() <= 63) {
      long start = from.longValue();
      if (start <= Long.MAX_VALUE - count) {
        long expected = start;
        for (int i = 0; i < count; i++) {
          BigInteger seq = observations.get(i).sequence();
          if (seq.bitLength() > 63 || seq.longValue() != expected) {
            throw new ContinuityException("Expected sequence " + expected + ", got " + seq);
          }
          expected++;
        }

        BigInteger next = header.nextSequence();
        if (next.bitLength() > 63 || next.longValue() != expected) {
          throw new ContinuityException("Expected nextSequence " + expected + ", got " + next);
        }

        BigInteger last = header.lastSequence();
        if (last != null && last.bitLength() <= 63) {
          long lastVal = last.longValue();
          if (lastVal < Long.MAX_VALUE && expected > lastVal + 1) {
            throw new ContinuityException("nextSequence exceeds buffer end");
          }
        }
        return;
      }
    }

    BigInteger expected = from;
    for (int i = 0; i < count; i++) {
      Observation observation = observations.get(i);
      if (!observation.sequence().equals(expected)) {
        throw new ContinuityException(
            "Expected sequence " + expected + ", got " + observation.sequence());
      }
      expected = expected.add(BigInteger.ONE);
    }
    if (!expected.equals(header.nextSequence())) {
      throw new ContinuityException(
          "Expected nextSequence " + expected + ", got " + header.nextSequence());
    }
    if (header.lastSequence() != null
        && expected.compareTo(header.lastSequence().add(BigInteger.ONE)) > 0) {
      throw new ContinuityException("nextSequence exceeds buffer end");
    }
  }
}
