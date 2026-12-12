package com.kevinherron.mtconnect;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Current state of a single DATA_SET or TABLE. Use from one thread in sequence order. Part 3
 * section 4.6 replaces each changed table row, including all of its cells.
 */
public final class DataSet {
  private final int maxEntries;
  private final Map<String, Observation.Entry> rows = new LinkedHashMap<>();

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
    return Collections.unmodifiableMap(rows);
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
    int size = replace ? 0 : rows.size();
    var changes = new LinkedHashMap<String, Observation.Entry>();
    for (var entry : observation.entries()) {
      String key = entry.key();
      if (key == null || key.isBlank() || changes.put(key, entry) != null) {
        throw new IllegalArgumentException("Missing or duplicate entry key");
      }

      if (!entry.element().children().isEmpty()) {
        var columns = new HashSet<String>();
        for (var cell : entry.cells()) {
          String column = cell.attribute("key");
          if (column == null || column.isBlank() || !columns.add(column)) {
            throw new IllegalArgumentException("Missing or duplicate cell key in row " + key);
          }
        }
      }

      boolean exists = !replace && rows.containsKey(key);
      if (entry.removed() && exists) {
        size--;
      } else if (!entry.removed() && !exists) {
        size++;
      }
    }
    if (size > maxEntries) {
      throw new IllegalArgumentException("Data set entry limit exceeded");
    }

    if (replace) {
      clear();
    }
    changes.forEach(
        (key, row) -> {
          if (row.removed()) {
            rows.remove(key);
          } else {
            rows.put(key, row);
          }
        });
  }
}
