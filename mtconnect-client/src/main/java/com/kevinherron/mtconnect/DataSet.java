package com.kevinherron.mtconnect;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Current state of a single DATA_SET or TABLE. Use from one thread in sequence order. Part 3
 * section 4.6 replaces each changed table row, including all of its cells.
 */
public final class DataSet {
  private final int maxEntries;
  private final Map<String, Observation.Entry> rows = new LinkedHashMap<>();
  private final Map<String, Observation.Entry> view = Collections.unmodifiableMap(rows);

  public DataSet() {
    this(100_000);
  }

  public DataSet(int maxEntries) {
    if (maxEntries <= 0) {
      throw new IllegalArgumentException("maxEntries must be positive");
    }
    this.maxEntries = maxEntries;
  }

  /** A read-only live view, in insertion order. */
  public Map<String, Observation.Entry> entries() {
    return view;
  }

  public void clear() {
    rows.clear();
  }

  /**
   * Apply a snapshot (current or discrete) or a delta (sample). Reset and unavailable always
   * discard previous rows. Invalid keys or exceeding the entry limit leave state unchanged.
   */
  public void apply(Observation observation, boolean snapshot) {
    if (observation.unavailable()) {
      clear();
      return;
    }

    boolean replace = snapshot || observation.element().attribute("resetTriggered") != null;
    List<Observation.Entry> entries = observation.entries();
    int entryCount = entries.size();
    if (entryCount == 0) {
      if (replace) {
        clear();
      }
      return;
    }

    if (entryCount == 1) {
      applySingle(entries.get(0), replace);
      return;
    }

    int size = replace ? 0 : rows.size();
    var seen = new HashSet<String>(mapCapacity(entryCount));
    var keys = new String[entryCount];
    var removedFlags = new boolean[entryCount];

    for (int i = 0; i < entryCount; i++) {
      Observation.Entry entry = entries.get(i);
      String key = entry.key();
      if (key == null || key.isBlank() || !seen.add(key)) {
        throw new IllegalArgumentException("Missing or duplicate entry key");
      }
      validateCells(entry, key);

      boolean removed = entry.removed();
      keys[i] = key;
      removedFlags[i] = removed;

      boolean exists = !replace && rows.containsKey(key);
      if (removed && exists) {
        size--;
      } else if (!removed && !exists) {
        size++;
      }
    }
    if (size > maxEntries) {
      throw new IllegalArgumentException("Data set entry limit exceeded");
    }

    if (replace) {
      clear();
    }
    for (int i = 0; i < entryCount; i++) {
      if (removedFlags[i]) {
        rows.remove(keys[i]);
      } else {
        rows.put(keys[i], entries.get(i));
      }
    }
  }

  private void applySingle(Observation.Entry entry, boolean replace) {
    String key = entry.key();
    if (key == null || key.isBlank()) {
      throw new IllegalArgumentException("Missing or duplicate entry key");
    }
    validateCells(entry, key);

    boolean removed = entry.removed();
    if (!removed) {
      int size = replace ? 1 : (rows.containsKey(key) ? rows.size() : rows.size() + 1);
      if (size > maxEntries) {
        throw new IllegalArgumentException("Data set entry limit exceeded");
      }
    }

    if (replace) {
      clear();
    }
    if (removed) {
      rows.remove(key);
    } else {
      rows.put(key, entry);
    }
  }

  private static void validateCells(Observation.Entry entry, String key) {
    if (entry.element().children().isEmpty()) {
      return;
    }
    List<XmlElement> cells = entry.cells();
    int cellCount = cells.size();
    if (cellCount == 0) {
      return;
    }
    if (cellCount == 1) {
      String column = cells.get(0).attribute("key");
      if (column == null || column.isBlank()) {
        throw new IllegalArgumentException("Missing or duplicate cell key in row " + key);
      }
      return;
    }

    var columns = new HashSet<String>(mapCapacity(cellCount));
    for (int i = 0; i < cellCount; i++) {
      String column = cells.get(i).attribute("key");
      if (column == null || column.isBlank() || !columns.add(column)) {
        throw new IllegalArgumentException("Missing or duplicate cell key in row " + key);
      }
    }
  }

  private static int mapCapacity(int expectedSize) {
    return Math.max(4, (int) (expectedSize / 0.75f) + 1);
  }
}
