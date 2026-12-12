package com.kevinherron.opcua.mtconnect;

import static com.kevinherron.opcua.mtconnect.Nodes.segment;

import com.kevinherron.mtconnect.Asset;
import com.kevinherron.mtconnect.Assets;
import com.kevinherron.mtconnect.XmlElement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.namespace.QName;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

/** The companion defines the lifecycle events. The browsable inventory is a local extension. */
final class AssetInventory {
  private static final int MAX_FIELDS = 100_000;
  private static final StatusCode BAD_NO_COMMUNICATION =
      new StatusCode(StatusCodes.Bad_NoCommunication);

  private record Entry(
      String id,
      String type,
      Instant timestamp,
      long hashLo,
      long hashHi,
      String archetype,
      Nodes nodes,
      int fields,
      boolean inventoryLimited) {
    boolean matchesMetadata(Asset next, String target) {
      return Objects.equals(archetype, target)
          && type.equals(next.type())
          && Objects.equals(timestamp, next.timestamp());
    }

    boolean matchesHash(long lo, long hi) {
      return hashLo == lo && hashHi == hi;
    }
  }

  private record Pending(
      Asset asset, Entry before, String target, boolean hasHash, long hashLo, long hashHi) {}

  private record Install(Entry previous, Entry next) {}

  static final class Prepared {
    static final Prepared NO_OP = new Prepared(null, List.of(), List.of(), List.of(), false);

    final Map<String, Entry> next;
    final List<Install> installs;
    final List<Entry> removed;
    final List<Runnable> changes;
    final boolean wasDisconnected;

    private Prepared(
        Map<String, Entry> next,
        List<Install> installs,
        List<Entry> removed,
        List<Runnable> changes,
        boolean wasDisconnected) {
      this.next = next;
      this.installs = installs;
      this.removed = removed;
      this.changes = changes;
      this.wasDisconnected = wasDisconnected;
    }
  }

  private volatile Map<String, Entry> entries = Map.of();
  private final Map<String, String> activeTypes = new ConcurrentHashMap<>();
  private volatile boolean disconnected;
  private final Nodes agent;
  private final String path;
  private final int fieldLimit;

  AssetInventory(Nodes agent, String path) {
    this(agent, path, MAX_FIELDS);
  }

  AssetInventory(Nodes agent, String path, int fieldLimit) {
    this.fieldLimit = fieldLimit;
    this.agent = agent;
    this.path = path;
  }

  int size() {
    return entries.size();
  }

  String typeOf(String id) {
    return id == null ? null : activeTypes.get(id);
  }

  void update(Assets response) {
    update(response, Integer.MAX_VALUE);
  }

  void update(Assets response, int requested) {
    commit(prepare(response, requested));
  }

  /**
   * Validate and stage an inventory replacement without mutating live Milo nodes or values. Safe to
   * run off the AgentMirror lock while observation updates proceed concurrently.
   */
  Prepared prepare(Assets response, int requested) {
    Map<String, Entry> currentEntries = entries;
    boolean wasDisconnected = disconnected;

    // Never infer removals from a truncated page. Validate identity before publishing any values.
    Long count = response.header().assetCount();
    List<Asset> returned = response.assets();
    if (count != null && count > returned.size()) {
      throw new IllegalArgumentException(
          "Incomplete inventory: agent reports "
              + count
              + " assets but returned "
              + returned.size());
    }

    var active = new HashMap<String, Asset>(mapCapacity(returned.size()));
    for (int i = 0, size = returned.size(); i < size; i++) {
      Asset asset = returned.get(i);
      if (!asset.removed() && active.put(asset.id(), asset) != null) {
        throw new IllegalArgumentException("Duplicate asset ID: " + asset.id());
      }
    }

    if (count == null
        && returned.size() >= requested
        && !active.keySet().containsAll(currentEntries.keySet())) {
      throw new IllegalArgumentException("Full inventory page without an asset count");
    }

    // Reserve unchanged entries first. Allocate the remainder by ID, independent of XML order.
    String namespace = response.element().name().getNamespaceURI();
    int activeSize = active.size();
    Map<String, Entry> next = null;
    List<Entry> retained = null;
    int available = fieldLimit;
    AssetHasher hasher = null;
    List<Pending> pending = null;
    int unchanged = 0;
    int existingMatched = 0;

    for (Asset asset : active.values()) {
      String id = asset.id();
      Entry before = currentEntries.get(id);
      if (before != null) {
        existingMatched++;
      }
      String target = archetype(asset, namespace, active);
      if (!wasDisconnected
          && before != null
          && !before.inventoryLimited
          && before.matchesMetadata(asset, target)) {
        if (hasher == null) {
          hasher = new AssetHasher();
        }
        hasher.hash(asset);
        if (before.matchesHash(hasher.lo, hasher.hi)) {
          if (retained == null) {
            retained = new ArrayList<>(activeSize);
          }
          retained.add(before);
          available -= before.fields;
          unchanged++;
          continue;
        }
        if (pending == null) {
          pending = new ArrayList<>();
        }
        pending.add(new Pending(asset, before, target, true, hasher.lo, hasher.hi));
      } else {
        if (pending == null) {
          pending = new ArrayList<>();
        }
        pending.add(new Pending(asset, before, target, false, 0L, 0L));
      }
    }

    if (unchanged == currentEntries.size()
        && activeSize == currentEntries.size()
        && !wasDisconnected) {
      return Prepared.NO_OP;
    }

    next = new HashMap<>(mapCapacity(activeSize));
    if (retained != null) {
      for (int i = 0, size = retained.size(); i < size; i++) {
        Entry entry = retained.get(i);
        next.put(entry.id, entry);
      }
    }

    List<Runnable> changes = List.of();
    List<Install> installs = List.of();
    if (pending != null) {
      if (pending.size() > 1) {
        pending.sort(Comparator.comparing(item -> item.asset.id()));
      }
      DateTime serverTime = DateTime.now();
      changes = new ArrayList<>();
      installs = new ArrayList<>(pending.size());

      for (int i = 0, size = pending.size(); i < size; i++) {
        Pending item = pending.get(i);
        Asset asset = item.asset;
        Entry before = item.before;
        String target = item.target;
        boolean hasHash = item.hasHash;
        long hashLo = item.hashLo;
        long hashHi = item.hashHi;

        if (!wasDisconnected
            && before != null
            && before.inventoryLimited
            && before.fields == available
            && before.matchesMetadata(asset, target)) {
          if (!hasHash) {
            if (hasher == null) {
              hasher = new AssetHasher();
            }
            hasher.hash(asset);
            hashLo = hasher.lo;
            hashHi = hasher.hi;
            hasHash = true;
          }
          if (before.matchesHash(hashLo, hashHi)) {
            next.put(asset.id(), before);
            available -= before.fields;
            continue;
          }
        }

        boolean sameTimestamp =
            !wasDisconnected
                && before != null
                && Objects.equals(before.timestamp, asset.timestamp());
        var nodes = agent.newGroup();
        var graph =
            new AssetGraph(
                nodes,
                before == null ? null : before.nodes,
                namespace,
                asset,
                serverTime,
                sameTimestamp,
                changes,
                available);
        String root = path + "/asset/" + segment(asset.id());
        graph.build(asset, root, agent.id(path + "/assets"));
        if (asset.deviceUuid() != null) {
          var device = nodes.id(path + "/device/" + segment(asset.deviceUuid()));
          if (agent.getNodeManager().containsNode(device)) {
            nodes.link(device, nodes.model.id("HasMTReference"), nodes.id(root));
          }
        }
        if (target != null) {
          nodes.link(
              nodes.id(root),
              nodes.model.id("HasMTReference"),
              nodes.id(path + "/asset/" + segment(target)));
        }
        if (!hasHash) {
          if (hasher == null) {
            hasher = new AssetHasher();
          }
          hasher.hash(asset);
          hashLo = hasher.lo;
          hashHi = hasher.hi;
        }
        Entry entry =
            new Entry(
                asset.id(),
                asset.type(),
                asset.timestamp(),
                hashLo,
                hashHi,
                target,
                nodes,
                graph.size(),
                graph.inventoryLimited());
        next.put(asset.id(), entry);
        installs.add(new Install(before, entry));
        available -= graph.size();
      }
    }

    List<Entry> removed = List.of();
    if (existingMatched < currentEntries.size()) {
      removed = new ArrayList<>(currentEntries.size() - existingMatched);
      for (var entry : currentEntries.entrySet()) {
        if (!next.containsKey(entry.getKey())) {
          removed.add(entry.getValue());
        }
      }
    }

    if (installs.isEmpty() && removed.isEmpty() && changes.isEmpty() && !wasDisconnected) {
      return Prepared.NO_OP;
    }

    return new Prepared(
        Collections.unmodifiableMap(next), installs, removed, changes, wasDisconnected);
  }

  void commit(Prepared prepared) {
    if (prepared == Prepared.NO_OP) {
      return;
    }

    for (int i = 0, size = prepared.installs.size(); i < size; i++) {
      Install install = prepared.installs.get(i);
      install.next.nodes.install(install.previous == null ? null : install.previous.nodes);
    }
    for (int i = 0, size = prepared.removed.size(); i < size; i++) {
      prepared.removed.get(i).nodes.remove();
    }
    for (int i = 0, size = prepared.changes.size(); i < size; i++) {
      prepared.changes.get(i).run();
    }

    entries = prepared.next;
    if (prepared.wasDisconnected || disconnected) {
      activeTypes.clear();
      for (Entry entry : prepared.next.values()) {
        activeTypes.put(entry.id, entry.type);
      }
    } else {
      for (int i = 0, size = prepared.removed.size(); i < size; i++) {
        activeTypes.remove(prepared.removed.get(i).id);
      }
      for (int i = 0, size = prepared.installs.size(); i < size; i++) {
        Entry entry = prepared.installs.get(i).next;
        activeTypes.put(entry.id, entry.type);
      }
    }
    disconnected = false;
  }

  private static String archetype(Asset asset, String namespace, Map<String, Asset> active) {
    if (asset.type().equals("CuttingTool")
        && namespace.equals(asset.element().name().getNamespaceURI())) {
      for (var ref : Metadata.elements(asset.element(), "CuttingToolArchetypeReference")) {
        // A source URL may refer to a different inventory. Never infer identity from toolId.
        if (ref.attribute("source") == null || ref.attribute("source").isBlank()) {
          Asset target = active.get(ref.text().strip());
          if (target != null
              && target.type().equals("CuttingToolArchetype")
              && namespace.equals(target.element().name().getNamespaceURI())) {
            return target.id();
          }
        }
      }
    }
    return null;
  }

  void disconnected() {
    if (disconnected) {
      return;
    }
    disconnected = true;
    activeTypes.clear();
    Map<String, Entry> currentEntries = entries;
    if (currentEntries.isEmpty()) {
      return;
    }
    DateTime now = DateTime.now();
    for (Entry entry : currentEntries.values()) {
      String root = path + "/asset/" + segment(entry.id) + "/property/";
      var id = agent.id(root + "AssetId");
      var type = agent.id(root + "AssetType");
      entry.nodes.forEachVariable(
          variable -> {
            if (variable.getNodeId().equals(id) || variable.getNodeId().equals(type)) {
              return;
            }
            var time = variable.getValue().sourceTime();
            variable.setValue(new DataValue(Variant.NULL_VALUE, BAD_NO_COMMUNICATION, time, now));
          });
    }
  }

  void clear() {
    Map<String, Entry> currentEntries = entries;
    entries = Map.of();
    activeTypes.clear();
    disconnected = false;
    for (Entry entry : currentEntries.values()) {
      entry.nodes.remove();
    }
  }

  void release() {
    Map<String, Entry> currentEntries = entries;
    entries = Map.of();
    activeTypes.clear();
    disconnected = false;
    for (Entry entry : currentEntries.values()) {
      entry.nodes.release();
    }
  }

  private static int mapCapacity(int expectedSize) {
    if (expectedSize <= 0) {
      return 0;
    }
    if (expectedSize < 3) {
      return expectedSize + 1;
    }
    if (expectedSize < (1 << 30)) {
      return (int) Math.ceil(expectedSize / 0.75d);
    }
    return Integer.MAX_VALUE;
  }

  /**
   * Allocation-free 128-bit structural fingerprint matching {@link Asset#equals} / {@link
   * XmlElement#equals} without sorting maps or retaining DOM trees.
   */
  private static final class AssetHasher {
    private static final long SEED_LO = 0x9E3779B97F4A7C15L;
    private static final long SEED_HI = 0xBF58476D1CE4E5B9L;
    private static final long MUL_LO = 0x9E3779B185EBCA87L;
    private static final long MUL_HI = 0xC2B2AE3D27D4EB4FL;

    long lo;
    long hi;

    void hash(Asset asset) {
      lo = SEED_LO;
      hi = SEED_HI;
      mixString(asset.id());
      Instant timestamp = asset.timestamp();
      if (timestamp == null) {
        mixLong(0L);
      } else {
        mixLong(1L);
        mixLong(timestamp.getEpochSecond());
        mixLong(timestamp.getNano());
      }
      mixElement(asset.element(), null, null);
      lo = fmix64(lo);
      hi = fmix64(hi);
    }

    private void mixElement(
        XmlElement element, Map<String, String> inheritedNamespaces, String parentUri) {
      QName name = element.name();
      String uri = name.getNamespaceURI();
      String prefix = name.getPrefix();
      if (uri.equals(parentUri) && prefix.isEmpty()) {
        mixLong(0x1111_1111_1111_1111L);
        mixString(name.getLocalPart());
      } else {
        mixLong(0x2222_2222_2222_2222L);
        mixQName(name);
      }

      Map<QName, String> attributes = element.attributes();
      int attrSize = attributes.size();
      mixLong(attrSize);
      if (attrSize > 0) {
        long sumLo = 0L;
        long sumHi = 0L;
        long xorLo = 0L;
        long xorHi = 0L;
        for (Map.Entry<QName, String> entry : attributes.entrySet()) {
          QName key = entry.getKey();
          String local = key.getLocalPart();
          long eLo = hashString64(local);
          long eHi = ((long) local.hashCode() << 32) ^ local.length();
          String attrUri = key.getNamespaceURI();
          if (!attrUri.isEmpty()) {
            eLo = mix64(eLo, hashString64(attrUri), MUL_LO);
            eHi = mix64(eHi, attrUri.hashCode(), MUL_HI);
          }
          String attrPrefix = key.getPrefix();
          if (!attrPrefix.isEmpty()) {
            eLo = mix64(eLo, hashString64(attrPrefix) ^ 0xA5A5A5A5L, MUL_LO);
            eHi = mix64(eHi, attrPrefix.hashCode() ^ 0x5A5A5A5AL, MUL_HI);
          }
          String val = entry.getValue();
          eLo = fmix64(mix64(eLo, hashString64(val), MUL_LO));
          eHi = fmix64(mix64(eHi, ((long) val.hashCode() << 32) ^ val.length() ^ eLo, MUL_HI));
          sumLo += eLo;
          sumHi += eHi;
          xorLo ^= eLo;
          xorHi ^= eHi;
        }
        mixLong(sumLo);
        mixLong(xorLo);
        mixLong(sumHi);
        mixLong(xorHi);
      }

      Map<String, String> namespaces = element.namespaces();
      if (namespaces == inheritedNamespaces
          || (inheritedNamespaces != null && namespaces.equals(inheritedNamespaces))) {
        mixLong(0x3333_3333_3333_3333L);
      } else {
        mixLong(0x4444_4444_4444_4444L);
        int nsSize = namespaces.size();
        mixLong(nsSize);
        if (nsSize > 0) {
          long sumLo = 0L;
          long sumHi = 0L;
          long xorLo = 0L;
          long xorHi = 0L;
          for (Map.Entry<String, String> entry : namespaces.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            long eLo = fmix64(mix64(hashString64(k), hashString64(v), MUL_LO));
            long eHi =
                fmix64(
                    mix64(
                        ((long) k.hashCode() << 32) ^ k.length(),
                        ((long) v.hashCode() << 32) ^ v.length() ^ eLo,
                        MUL_HI));
            sumLo += eLo;
            sumHi += eHi;
            xorLo ^= eLo;
            xorHi ^= eHi;
          }
          mixLong(sumLo);
          mixLong(xorLo);
          mixLong(sumHi);
          mixLong(xorHi);
        }
      }

      List<String> textSegments = element.textSegments();
      int textCount = textSegments.size();
      mixLong(textCount);
      for (int i = 0; i < textCount; i++) {
        mixString(textSegments.get(i));
      }

      List<XmlElement> children = element.children();
      int childCount = children.size();
      mixLong(childCount);
      for (int i = 0; i < childCount; i++) {
        mixElement(children.get(i), namespaces, uri);
      }
    }

    private void mixQName(QName name) {
      mixString(name.getNamespaceURI());
      mixString(name.getLocalPart());
      mixString(name.getPrefix());
    }

    private void mixString(String value) {
      if (value == null) {
        mixLong(-1L);
        return;
      }
      int len = value.length();
      long sLo = hashString64(value);
      long sHi = ((long) value.hashCode() << 32) ^ len;
      lo = mix64(lo, sLo, MUL_LO);
      hi = mix64(hi, sHi ^ Long.rotateLeft(sLo, 19), MUL_HI);
    }

    private void mixLong(long value) {
      lo = mix64(lo, value, MUL_LO);
      hi = mix64(hi, value ^ 0x94D049BB133111EBL, MUL_HI);
    }

    private static long mix64(long acc, long value, long mul) {
      acc ^= value;
      acc = Long.rotateLeft(acc, 27) * mul + 0x52DCE729L;
      return acc;
    }

    private static long hashString64(String s) {
      int len = s.length();
      long h = 0xCBF29CE484222325L ^ len;
      int i = 0;
      for (; i + 3 < len; i += 4) {
        long chunk =
            ((long) s.charAt(i))
                | ((long) s.charAt(i + 1) << 16)
                | ((long) s.charAt(i + 2) << 32)
                | ((long) s.charAt(i + 3) << 48);
        h = (h ^ chunk) * 0x100000001B3L;
      }
      for (; i < len; i++) {
        h = (h ^ s.charAt(i)) * 0x100000001B3L;
      }
      return h;
    }

    private static long fmix64(long k) {
      k ^= k >>> 33;
      k *= 0xFF51AFD7ED558CCDL;
      k ^= k >>> 33;
      k *= 0xC4CEB9FE1A85EC53L;
      k ^= k >>> 33;
      return k;
    }
  }
}
