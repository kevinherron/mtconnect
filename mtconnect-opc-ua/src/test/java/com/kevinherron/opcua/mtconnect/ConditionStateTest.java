package com.kevinherron.opcua.mtconnect;

import static org.junit.jupiter.api.Assertions.*;

import com.kevinherron.mtconnect.Observation;
import com.kevinherron.mtconnect.XmlElement;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.xml.namespace.QName;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.junit.jupiter.api.Test;

class ConditionStateTest {
  private static final Instant TIME = Instant.parse("2026-03-01T00:00:00Z");
  private final List<ConditionState.Transition> changes = new ArrayList<>();
  private final List<String> levelsOnClear = new ArrayList<>();
  private final ConditionState state = new ConditionState("faults", this::record);

  private void record(ConditionState.Transition change) {
    changes.add(change);
    if (change.severity() == 0) {
      levelsOnClear.add(state.level());
    }
  }

  @Test
  void keyPrefersConditionIdThenNativeCodeThenText() {
    accept("Warning", Map.of(new QName("nativeCode"), "A"), "first");
    accept("Warning", Map.of(), "second");
    accept("Fault", Map.of(new QName("conditionId"), "", new QName("nativeCode"), "A"), "third");
    assertArrayEquals(new String[] {"A", "second", ""}, state.activeCodes());
    assertEquals("Fault", state.level());

    // An empty ID is a real activation key, but an empty Normal clears every key.
    changes.clear();
    accept("Normal", "", "reset");
    assertEquals(
        List.of("A", "second", ""), changes.stream().map(ConditionState.Transition::key).toList());
    assertEquals(
        List.of(500, 500, 1000),
        changes.stream().map(ConditionState.Transition::previousSeverity).toList());
    assertTrue(changes.stream().allMatch(t -> t.severity() == 0 && t.text().equals("reset")));
    assertEquals("Normal", state.level());
  }

  @Test
  void snapshotClearsOnlyOmittedActivationsAtCreationTime() {
    accept("Fault", "A", "first");
    accept("Fault", "B", "second");
    state.beginSnapshot();
    accept("Warning", "B", "cooling");
    assertEquals(1000, changes.get(2).previousSeverity());
    assertEquals("Fault", state.level());

    Instant created = TIME.plusSeconds(10);
    assertTrue(state.endSnapshot(created));
    assertEquals(
        new ConditionState.Transition("A", 1000, 0, created, StatusCode.GOOD, "", null),
        changes.get(3));
    assertArrayEquals(new String[] {"B"}, state.activeCodes());
    assertEquals("Warning", state.level());
    assertFalse(state.endSnapshot(created));
    assertEquals(4, changes.size());
  }

  @Test
  void codedLossDisablesTheNamedActivationBeforeInferringTheRest() {
    accept("Warning", "A", "first");
    accept("Fault", "B", "second");
    changes.clear();
    var status = new StatusCode(StatusCodes.Bad_NotConnected);
    assertEquals(status, accept("Unavailable", "B", "offline"));
    assertEquals(2, changes.size());
    assertEquals("B", changes.get(0).key());
    assertEquals("offline", changes.get(0).text());
    assertEquals("B", changes.get(0).attributes().attribute("conditionId"));
    assertEquals(
        new ConditionState.Transition("A", 500, 0, TIME, status, "", null), changes.get(1));
    assertEquals(List.of("Warning", "Normal"), levelsOnClear);
    assertEquals(0, state.activeCodes().length);
  }

  @Test
  void unqualifiedLossAppliesItsAttributesToEachActivationOrTheEmptyKey() {
    var status = new StatusCode(StatusCodes.Bad_NotConnected);
    accept("Warning", "A", "first");
    accept("Fault", "B", "second");
    changes.clear();
    assertEquals(status, accept("Unavailable", Map.of(), "offline"));
    assertEquals(status, accept("Unavailable", Map.of(), "offline"));
    assertEquals(
        List.of("A", "B", ""), changes.stream().map(ConditionState.Transition::key).toList());
    assertTrue(
        changes.stream().allMatch(t -> t.quality().equals(status) && t.text().equals("offline")));
  }

  @Test
  void lossDuringSnapshotLeavesNoPendingClears() {
    accept("Warning", "A", "first");
    state.beginSnapshot();
    var status = new StatusCode(StatusCodes.Bad_NoCommunication);
    Instant lost = TIME.plusSeconds(5);
    state.disable(status, lost);
    assertEquals(
        new ConditionState.Transition("A", 500, 0, lost, status, "", null), changes.get(1));
    assertFalse(state.endSnapshot(lost.plusSeconds(1)));
    assertEquals(2, changes.size());
  }

  @Test
  void unknownLevelDisablesAtTheSummarySourceTime() {
    accept("Warning", "A", "first");
    Instant sourceTime = TIME.plusSeconds(1);
    var xml =
        new XmlElement(new QName("Unknown"), Map.of(), Map.of(), List.of("ignored"), List.of());
    var observation =
        new Observation("unit", "component", "CONDITION", "faults", BigInteger.TWO, TIME, xml);
    var status = new StatusCode(StatusCodes.Bad_DecodingError);
    assertEquals(status, state.accept(observation, sourceTime));
    assertEquals(
        new ConditionState.Transition("A", 500, 0, sourceTime, status, "", null), changes.get(1));
  }

  @Test
  void rejectsOnlyNewActivationsAtCapacity() {
    for (int i = 0; i < 4096; i++) {
      accept("Warning", Integer.toString(i), "active");
    }
    assertEquals(4096, state.activeCodes().length);
    accept("Fault", "4095", "escalated");
    assertEquals(500, changes.get(4096).previousSeverity());
    assertEquals("Fault", state.level());
    var error =
        assertThrows(IllegalArgumentException.class, () -> accept("Warning", "4096", "overflow"));
    assertEquals("Too many concurrent conditions for faults", error.getMessage());
    assertEquals(4097, changes.size());
    accept("Normal", "4095", "clear");
    accept("Warning", "4096", "accepted");
    assertEquals("4096", state.activeCodes()[4095]);
    assertEquals("Warning", state.level());
  }

  @Test
  void tracksFaultCountAndCachesActiveCodesAcrossSeverityTransitions() {
    String[] initialEmpty = state.activeCodes();
    assertEquals(0, initialEmpty.length);
    assertEquals("Normal", state.level());

    // Clearing an empty state leaves level Normal and reuses the shared empty array.
    accept("Normal", "", "noop");
    assertSame(initialEmpty, state.activeCodes());
    assertEquals("Normal", state.level());

    // Normal -> Warning -> Fault (A) -> Fault (B) -> Warning (A) -> Normal (B) -> Normal (A).
    accept("Warning", "A", "warn");
    assertEquals("Warning", state.level());
    String[] onlyA = state.activeCodes();
    assertArrayEquals(new String[] {"A"}, onlyA);

    accept("Fault", "A", "escalated");
    assertEquals("Fault", state.level());
    assertSame(onlyA, state.activeCodes());

    accept("Fault", "B", "second fault");
    assertEquals("Fault", state.level());
    String[] both = state.activeCodes();
    assertArrayEquals(new String[] {"A", "B"}, both);

    // Downgrading A still leaves Fault B active.
    accept("Warning", "A", "downgraded");
    assertEquals("Fault", state.level());
    assertSame(both, state.activeCodes());

    // Snapshot omitting Fault B clears B and drops level to Warning.
    state.beginSnapshot();
    accept("Warning", "A", "still warning");
    assertTrue(state.endSnapshot(TIME.plusSeconds(5)));
    assertEquals("Warning", state.level());
    assertArrayEquals(new String[] {"A"}, state.activeCodes());

    // Clearing final Warning returns to Normal and reuses the shared empty array.
    accept("Normal", "A", "clear");
    assertEquals("Normal", state.level());
    assertSame(initialEmpty, state.activeCodes());

    // Disabling an active fault resets fault count cleanly.
    accept("Fault", "C", "trip");
    assertEquals("Fault", state.level());
    state.disable(new StatusCode(StatusCodes.Bad_NoCommunication), TIME.plusSeconds(10));
    assertEquals("Normal", state.level());
    assertSame(initialEmpty, state.activeCodes());
    accept("Warning", "D", "after disable");
    assertEquals("Warning", state.level());
  }

  private StatusCode accept(String level, String code, String text) {
    return accept(level, Map.of(new QName("conditionId"), code), text);
  }

  private StatusCode accept(String level, Map<QName, String> attributes, String text) {
    var xml = new XmlElement(new QName(level), attributes, Map.of(), List.of(text), List.of());
    return state.accept(
        new Observation("unit", "component", "CONDITION", "faults", BigInteger.ONE, TIME, xml),
        TIME);
  }
}
