package com.kevinherron.mtconnect;

import java.io.IOException;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

final class Follower implements AgentSubscription {
  private static final int PAGE_SIZE = 1024;

  private final MtConnectClient client;
  private final Duration interval;
  private final Duration heartbeat;
  private final long probeNanos;
  private final AgentListener listener;
  private final Thread streamReader;
  private ScheduledFuture<?> wakeup;
  private AgentSubscription request;

  // Only a single response or stream read advances this state at a time.
  private Devices model;
  private Header cursor;
  private int count;
  private boolean overlap;
  private Streams awaitingProbe;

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
    streamReader = heartbeat == null ? null : new Thread(this::streamLoop, "mtconnect-stream");
  }

  void start() {
    if (streamReader != null) {
      streamReader.setDaemon(true);
      streamReader.start();
    } else {
      schedule(0);
    }
  }

  @Override
  public void close() {
    AgentSubscription active;
    synchronized (this) {
      if (closed) return;
      closed = true;
      if (wakeup != null) PollingService.cancelTimer(client.polling().timer, wakeup);
      active = request;
      request = null;
    }
    if (active != null) active.close();
    if (streamReader != null) {
      streamReader.interrupt();
      client.cancelRequests(streamReader);
    }
    client.release(this);
  }

  private synchronized void schedule(long delay) {
    if (closed) return;
    request = null;
    try {
      wakeup = client.polling().timer.schedule(this::poll, delay, TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      close();
      throw e;
    }
  }

  // Each turn issues one finite request. A backlogged agent rejoins the queue after each page.
  private synchronized void poll() {
    if (closed) return;
    wakeup = null;
    var service = client.polling();
    try {
      if (model == null || awaitingProbe != null) {
        request =
            client.request(
                "probe", Query.empty(), Devices.class, service.synchronization, this::receive);
      } else if (cursor == null) {
        request =
            client.request(
                "current", Query.empty(), Streams.class, service.synchronization, this::receive);
      } else {
        var query = Query.empty().from(from()).count(count);
        request = client.request("sample", query, Streams.class, service.samples, this::receive);
      }
    } catch (IllegalStateException e) {
      // The owning client can close between the wake-up and registering the next request.
      close();
    }
  }

  private void receive(MtConnectDocument document, IOException failure) {
    if (closed) return;
    try {
      long delay;
      try {
        if (failure != null) throw failure;
        delay = advance(document);
      } catch (IOException e) {
        if (closed) return;
        if (failure instanceof AgentException error
            && cursor != null
            && awaitingProbe == null
            && !overlap
            && count > 1
            && cursor.nextSequence().compareTo(BigInteger.ONE) > 0
            && outOfRange(error)) {
          // Strict agents reject lastSequence + 1. Request one known observation and verify it.
          overlap = true;
          delay = 0;
        } else {
          model = null;
          cursor = null;
          awaitingProbe = null;
          delay = retry(e);
        }
      }
      schedule(delay);
    } catch (RuntimeException | Error e) {
      close();
      throw e;
    }
  }

  private long advance(MtConnectDocument document) throws IOException {
    if (model == null) {
      initialize((Devices) document);
      return 0;
    }
    if (cursor == null) {
      snapshot((Streams) document);
      return interval.toMillis();
    }

    Streams sample;
    if (awaitingProbe != null) {
      verifyProbe((Devices) document);
      sample = awaitingProbe;
      awaitingProbe = null;
    } else {
      sample = validate((Streams) document);
      if (needsProbe(sample)) {
        awaitingProbe = sample;
        return 0;
      }
    }

    BigInteger next = cursor.nextSequence();
    publish(sample);
    boolean caughtUp =
        cursor.nextSequence().equals(next)
            || cursor.lastSequence() == null
            || cursor.nextSequence().compareTo(cursor.lastSequence()) > 0;
    return caughtUp ? interval.toMillis() : 0;
  }

  private long retry(IOException failure) {
    listener.onFailure(failure);
    long delay = backoffMillis;
    backoffMillis = Math.min(30000, delay * 2);
    return delay;
  }

  // Multipart streams have a blocking reader. Both hosts use only finite polling requests.
  private void streamLoop() {
    try {
      while (!closed) {
        try {
          initialize(client.probe());
          snapshot(client.current());
          if (closed) return;
          var query =
              Query.empty().from(from()).count(count).interval(interval).heartbeat(heartbeat);
          try (var stream = client.streamSample(query)) {
            while (!closed) {
              var sample = validate(stream.read());
              if (needsProbe(sample)) verifyProbe(client.probe());
              publish(sample);
            }
          }
        } catch (IOException e) {
          if (closed) return;
          Thread.sleep(retry(e));
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      client.release(this);
    }
  }

  private void initialize(Devices devices) {
    model = devices;
    lastProbe = System.nanoTime();
    modelChangeTime = model.header().deviceModelChangeTime();
    overlap = false;
  }

  private void snapshot(Streams current) throws IOException {
    Header header = current.header();
    checkModel(model.header(), header);
    verifySnapshot(current);

    count = header.bufferSize() == null ? 100 : (int) Math.min(PAGE_SIZE, header.bufferSize());
    if (count < 1) throw new ContinuityException("Empty observation buffer");

    if (!closed) listener.onModel(model);
    if (!closed) listener.onCurrent(current);
    cursor = header;
  }

  private BigInteger from() {
    BigInteger next = cursor.nextSequence();
    return overlap ? next.subtract(BigInteger.ONE) : next;
  }

  private Streams validate(Streams sample) throws IOException {
    Header header = sample.header();
    checkModel(cursor, header);
    BigInteger next = cursor.nextSequence();
    verifyWindow(from(), sample);
    if (overlap) {
      var values = sample.observations();
      if (values.isEmpty()) {
        throw new ContinuityException("Expected overlap observation " + from());
      }
      sample = new Streams(header, values.subList(1, values.size()), sample.element());
    }

    // A heartbeat cannot leave unfiltered observations pending indefinitely.
    if (sample.observations().isEmpty()
        && header.lastSequence() != null
        && next.compareTo(header.lastSequence()) <= 0) {
      throw new ContinuityException("No progress with buffered observations at " + next);
    }

    return sample;
  }

  private boolean needsProbe(Streams sample) {
    boolean legacyRefresh =
        sample.header().deviceModelChangeTime() == null
            && System.nanoTime() - lastProbe >= probeNanos;
    return legacyRefresh || hasModelChange(sample.observations());
  }

  private void verifyProbe(Devices fresh) throws ContinuityException {
    checkModel(model.header(), fresh.header());
    if (!model.devices().equals(fresh.devices()))
      throw new ContinuityException("Probe model changed");
    lastProbe = System.nanoTime();
  }

  private void publish(Streams sample) throws IOException {
    if (!closed) {
      listener.onSample(sample);
      cursor = sample.header();
      backoffMillis = 250;
    }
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
