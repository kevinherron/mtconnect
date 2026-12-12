package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class DataSetTest {
  @Test
  void insertRemoveResetAndUnavailable() throws IOException {
    var data = new DataSet();
    assertSame(data.entries(), data.entries());
    data.apply(dataSet("<Entry key='x'>10</Entry><Entry key='y'>20</Entry>"), true);
    data.apply(
        dataSet("<Entry key='x' removed='true'/><VariableEntry key='z'>30</VariableEntry>"), false);
    assertEquals(Set.of("y", "z"), data.entries().keySet());
    assertEquals("30", data.entries().get("z").value());
    data.apply(
        observation("VariableDataSet", "resetTriggered='MANUAL'", "<Entry key='a'>1</Entry>"),
        false);
    assertEquals(Set.of("a"), data.entries().keySet());
    data.apply(dataSet("UNAVAILABLE"), false);
    assertTrue(data.entries().isEmpty());
  }

  @Test
  void singleEntryFastPathHandlesUpdateRemovalResetAndLimit() throws IOException {
    var data = new DataSet(2);
    data.apply(dataSet("<Entry key='a'>1</Entry>"), false);
    data.apply(dataSet("<Entry key='b'>2</Entry>"), false);
    // Updating an existing key at capacity succeeds.
    data.apply(dataSet("<Entry key='a'>10</Entry>"), false);
    assertEquals("10", data.entries().get("a").value());
    // Adding a third key fails atomically without modifying existing state.
    assertThrows(
        IllegalArgumentException.class,
        () -> data.apply(dataSet("<Entry key='c'>3</Entry>"), false));
    assertEquals(List.of("a", "b"), List.copyOf(data.entries().keySet()));
    // Removing an absent key is a no-op; removing an existing key frees space.
    data.apply(dataSet("<Entry key='missing' removed='true'/>"), false);
    assertEquals(2, data.entries().size());
    data.apply(dataSet("<Entry key='a' removed='true'/>"), false);
    assertEquals(List.of("b"), List.copyOf(data.entries().keySet()));
    // Empty delta preserves state; empty reset clears state.
    data.apply(dataSet(""), false);
    assertEquals(List.of("b"), List.copyOf(data.entries().keySet()));
    data.apply(observation("VariableDataSet", "resetTriggered='MANUAL'", ""), false);
    assertTrue(data.entries().isEmpty());
    // Single-entry table cell validation rejects blank cell key.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            data.apply(
                observation("WorkOffsetTable", "", "<Entry key='1'><Cell key=' '>5</Cell></Entry>"),
                false));
    assertTrue(data.entries().isEmpty());
  }

  @Test
  void multiEntryUpdatePreservesOrderAndCountsRemovalsAtomically() throws IOException {
    var data = new DataSet(2);
    data.apply(dataSet("<Entry key='a'>1</Entry><Entry key='b'>2</Entry>"), true);
    // Remove one and add one in the same observation at maxEntries=2.
    data.apply(dataSet("<Entry key='a' removed='true'/><Entry key='c'>3</Entry>"), false);
    assertEquals(List.of("b", "c"), List.copyOf(data.entries().keySet()));
    assertEquals("3", data.entries().get("c").value());
  }

  @Test
  void tablesReplaceWholeRowsAndDiscreteSamplesReplaceState() throws IOException {
    var table = new DataSet();
    table.apply(
        observation(
            "WorkOffsetTable",
            "",
            """
      <Entry key="1"><Cell key="X">1</Cell><Cell key="Y">2</Cell></Entry>
      <Entry key="2"><Cell key="X">3</Cell></Entry>
      """),
        true);
    table.apply(
        observation(
            "WorkOffsetTable",
            "",
            "<TableEntry key='1'><TableCell key='Y'>4</TableCell></TableEntry>"),
        false);
    assertEquals(2, table.entries().size());
    var cells = table.entries().get("1").cells();
    assertEquals(1, cells.size());
    assertEquals("4", cells.get(0).text());
    table.apply(observation("WorkOffsetTable", "", ""), true);
    assertTrue(table.entries().isEmpty());
  }

  @Test
  void invalidDeltasLeavePriorStateIntact() throws IOException {
    var data = new DataSet(1);
    data.apply(dataSet("<Entry key='x'>1</Entry>"), true);
    assertThrows(
        IllegalArgumentException.class,
        () -> data.apply(dataSet("<Entry key='y'>2</Entry>"), false));
    assertThrows(
        IllegalArgumentException.class,
        () -> data.apply(dataSet("<Entry key='x'/><Entry key='x'/>"), true));
    assertThrows(IllegalArgumentException.class, () -> data.apply(dataSet("<Entry/>"), true));
    String duplicateCells = "<Entry key='x'><Cell key='A'>1</Cell><Cell key='A'>2</Cell></Entry>";
    assertThrows(
        IllegalArgumentException.class,
        () -> data.apply(observation("WorkOffsetTable", "", duplicateCells), false));
    assertEquals("1", data.entries().get("x").value());
  }

  private static Observation dataSet(String body) throws IOException {
    return observation("VariableDataSet", "", body);
  }

  private static Observation observation(String type, String attrs, String body)
      throws IOException {
    String group =
        "<Events><%1$s dataItemId='a' sequence='1' timestamp='%2$s' %3$s>%4$s</%1$s></Events>"
            .formatted(type, TIME, attrs, body);
    return ((Streams) decode(streams(2, 1, group))).observations().get(0);
  }
}
