package com.kevinherron.opcua.mtconnect;

import com.kevinherron.mtconnect.Observation;
import com.kevinherron.mtconnect.XmlElement;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;

/** Activations of one condition source. Report each transition before applying the next one. */
final class ConditionState {
  private static final int MAX_ACTIVE = 4096;
  private static final String[] EMPTY_CODES = new String[0];
  private static final StatusCode BAD_NOT_CONNECTED = new StatusCode(StatusCodes.Bad_NotConnected);
  private static final StatusCode BAD_DECODING_ERROR =
      new StatusCode(StatusCodes.Bad_DecodingError);

  record Transition(
      String key,
      int previousSeverity,
      int severity,
      Instant time,
      StatusCode quality,
      String text,
      XmlElement attributes) {}

  private final String itemId;
  private final Consumer<Transition> listener;
  private final Map<String, Integer> active = new LinkedHashMap<>();
  private final Set<String> unconfirmed = new HashSet<>();
  private int faultCount;
  private String[] cachedCodes = EMPTY_CODES;

  ConditionState(String itemId, Consumer<Transition> listener) {
    this.itemId = itemId;
    this.listener = listener;
  }

  String level() {
    return active.isEmpty() ? "Normal" : faultCount > 0 ? "Fault" : "Warning";
  }

  String[] activeCodes() {
    String[] codes = cachedCodes;
    if (codes == null) {
      codes = active.isEmpty() ? EMPTY_CODES : active.keySet().toArray(String[]::new);
      cachedCodes = codes;
    }
    return codes;
  }

  void beginSnapshot() {
    unconfirmed.addAll(active.keySet());
  }

  /** A fresh snapshot can omit clears missed since the last sample. */
  boolean endSnapshot(Instant created) {
    if (unconfirmed.isEmpty()) {
      return false;
    }
    for (String key : List.copyOf(unconfirmed)) {
      transition(key, 0, created, StatusCode.GOOD, "", null);
    }
    return true;
  }

  void disable(StatusCode quality, Instant time) {
    clearAll(time, quality, "", null);
    unconfirmed.clear();
  }

  private void clearAll(Instant time, StatusCode quality, String text, XmlElement attributes) {
    if (active.isEmpty()) {
      return;
    }
    for (String key : List.copyOf(active.keySet())) {
      transition(key, 0, time, quality, text, attributes);
    }
  }

  /**
   * Return the summary quality after applying the observation. Inferred disables use the source
   * time of the bad summary, while explicit changes keep the observation timestamp.
   */
  StatusCode accept(Observation observation, Instant lossTime) {
    String code = observation.conditionId();
    Instant time = observation.timestamp();
    XmlElement xml = observation.element();
    String text = observation.value();

    if (observation.unavailable()) {
      if (code != null || active.isEmpty()) {
        transition(Objects.toString(code, ""), 0, time, BAD_NOT_CONNECTED, text, xml);
      } else {
        clearAll(time, BAD_NOT_CONNECTED, text, xml);
      }
      // A coded observation supplies metadata only for its own activation.
      disable(BAD_NOT_CONNECTED, lossTime);
      return BAD_NOT_CONNECTED;
    }

    switch (observation.type()) {
      case "Warning", "Fault" -> {
        String key = Objects.toString(code, text);
        int severity = observation.type().equals("Fault") ? 1000 : 500;
        transition(key, severity, time, StatusCode.GOOD, text, xml);
      }
      case "Normal" -> {
        if (code != null && !code.isEmpty()) {
          transition(code, 0, time, StatusCode.GOOD, text, xml);
        } else {
          clearAll(time, StatusCode.GOOD, text, xml);
        }
      }
      default -> {
        disable(BAD_DECODING_ERROR, lossTime);
        return BAD_DECODING_ERROR;
      }
    }
    return StatusCode.GOOD;
  }

  private void transition(
      String key,
      int severity,
      Instant time,
      StatusCode quality,
      String text,
      XmlElement attributes) {
    unconfirmed.remove(key);
    int previous = active.getOrDefault(key, 0);
    if (severity > 0) {
      if (previous == 0 && active.size() >= MAX_ACTIVE) {
        throw new IllegalArgumentException("Too many concurrent conditions for " + itemId);
      }
      active.put(key, severity);
      if (previous == 0) {
        cachedCodes = null;
      }
    } else if (previous != 0) {
      active.remove(key);
      cachedCodes = active.isEmpty() ? EMPTY_CODES : null;
    }
    if (previous == 1000 && severity != 1000) {
      faultCount--;
    } else if (previous != 1000 && severity == 1000) {
      faultCount++;
    }
    listener.accept(new Transition(key, previous, severity, time, quality, text, attributes));
  }
}
