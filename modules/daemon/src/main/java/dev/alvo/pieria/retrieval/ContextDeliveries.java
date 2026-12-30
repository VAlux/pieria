package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.retrieval.ContextRenderer.Packed;
import dev.alvo.pieria.retrieval.ContextRenderer.Unit;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.Hash;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Which evidence each agent's context window has already received, kept in memory only. Losing any of it repeats
 * evidence and never hides evidence: a unit is left out only after a client confirmed it was handed over, or for the few
 * seconds another request is handing it over.
 *
 * <p>The map is guarded by {@code this} and each partition by itself. No code takes the map's lock while it holds a
 * partition's, and neither is held during a storage, model or transport call.
 */
final class ContextDeliveries implements MemoryStore.RemovalListener {
  static final int MAX_PARTITIONS = 1000;
  static final int MAX_ACKNOWLEDGED = 2000;
  static final Duration IDLE = Duration.ofHours(24);
  static final Duration CLAIM = Duration.ofSeconds(30);

  /**
   * One context window reading one way. {@code asOf} and {@code knownAsOf} are set only when the caller fixed them, so
   * the moving default "now" stays in one partition.
   */
  record Window(String rootId, String client, String worktree, String session, String subagent, String generation,
                SourceFilter filter, Set<String> subtree, Instant asOf, Instant knownAsOf) {}

  /** A section of a memory. The memory id is kept so forgetting can find it; the rest is a digest. */
  private record Section(String memoryId, String digest) {}

  /** A section as one reader was shown it: {@code state} covers everything around the text that they rely on. */
  private record Key(Section section, String state) {}

  private record Claim(Set<Key> keys, Instant expiresAt) {}

  private static final class Partition {
    private final Window window;
    /**
     * The last state each section was seen in, and only the last: a warning that comes and goes brings the claim back
     * twice. In access order, so matching a section again keeps it.
     */
    private final Map<Section, String> acknowledged = new LinkedHashMap<>(16, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<Section, String> eldest) {
        return size() > MAX_ACKNOWLEDGED;
      }
    };
    private final Map<String, Claim> claims = new LinkedHashMap<>();
    /** Evicted, reset or deleted while a request was still using it: nothing more is recorded here. */
    private boolean closed;
    /** Guarded by the map's lock, unlike the rest. */
    private Instant usedAt;

    private Partition(Window window) {
      this.window = window;
    }
  }

  private final Map<Window, Partition> partitions = new LinkedHashMap<>(16, 0.75f, true);
  private final Map<String, Partition> receipts = new ConcurrentHashMap<>();
  private final SecureRandom random = new SecureRandom();
  private final Clock clock;

  ContextDeliveries(Clock clock) {
    this.clock = clock;
  }

  /** How many memories this window has at least part of, counting those being handed over right now. */
  int held(Window window) {
    Partition partition = open(window);
    synchronized (partition) {
      expireClaims(partition);
      return (int) Stream.concat(partition.acknowledged.keySet().stream(),
          partition.claims.values().stream().flatMap(claim -> claim.keys.stream()).map(Key::section))
        .map(Section::memoryId).distinct().count();
    }
  }

  /** Packs the units this window has not received and claims the ones that made it into the text. */
  ContextResponse deliver(Window window, List<Unit> units, Function<List<Unit>, Packed> pack) {
    if (units.isEmpty()) return pack.apply(units).response().withDelivery(null, "no_match", null);
    Map<Unit, Key> keys = new LinkedHashMap<>();
    units.forEach(unit -> keys.put(unit, key(unit)));
    Partition partition = open(window);

    // Packing counts tokens, so it runs unlocked. It is repeated under the lock only if another request got in between.
    List<Unit> offered;
    synchronized (partition) {
      offered = available(partition, keys);
    }
    Packed packed = pack.apply(offered);
    synchronized (partition) {
      List<Unit> current = available(partition, keys);
      if (!current.equals(offered)) packed = pack.apply(current);
      if (current.isEmpty()) return nothingLeft(partition, keys, packed.response());
      if (partition.closed || packed.units().isEmpty()) return packed.response();
      byte[] bytes = new byte[16];
      random.nextBytes(bytes);
      String id = Hash.hex(bytes);
      partition.claims.put(id, new Claim(packed.units().stream().map(keys::get).collect(Collectors.toCollection(LinkedHashSet::new)),
        clock.instant().plus(CLAIM)));
      receipts.put(id, partition);
      return packed.response().withDelivery(id, null, null);
    }
  }

  private ContextResponse nothingLeft(Partition partition, Map<Unit, Key> keys, ContextResponse empty) {
    return partition.claims.values().stream().filter(claim -> keys.values().stream().anyMatch(claim.keys::contains))
      .map(Claim::expiresAt).min(Instant::compareTo)
      .map(next -> empty.withDelivery(null, "pending_delivery",
        (int) Math.max(1, Math.ceilDiv(Duration.between(clock.instant(), next).toMillis(), 1000))))
      .orElseGet(() -> empty.withDelivery(null, "all_seen", null));
  }

  /**
   * The client has the text ({@code delivered}) or never got it. An unknown, expired or foreign receipt changes nothing,
   * and the caller is not told which it was.
   */
  void settle(String id, String rootId, String client, boolean delivered) {
    Partition partition = receipts.get(id);
    if (partition == null || !partition.window.rootId.equals(rootId) || !partition.window.client.equals(client)) return;
    synchronized (partition) {
      expireClaims(partition);
      Claim claim = partition.claims.remove(id);
      receipts.remove(id);
      if (claim != null && delivered) claim.keys.forEach(key -> partition.acknowledged.put(key.section, key.state));
    }
  }

  /** Forgets everything one client's session received in one profile, in every generation, worktree and subagent. */
  void reset(String rootId, String client, String session) {
    close(remove(window -> window.rootId.equals(rootId) && window.client.equals(client) && window.session.equals(session)));
  }

  @Override
  public void profileDeleted(String profileId) {
    close(remove(window -> window.subtree.contains(profileId)));
  }

  @Override
  public void memoryForgotten(String memoryId) {
    List<Partition> all;
    synchronized (this) {
      all = List.copyOf(partitions.values());
    }
    for (Partition partition : all) {
      synchronized (partition) {
        partition.acknowledged.keySet().removeIf(section -> section.memoryId.equals(memoryId));
        partition.claims.values().forEach(claim -> claim.keys.removeIf(key -> key.section.memoryId.equals(memoryId)));
      }
    }
  }

  private Partition open(Window window) {
    List<Partition> evicted = new ArrayList<>();
    Partition partition;
    synchronized (this) {
      Instant now = clock.instant();
      partition = partitions.get(window);
      if (partition != null && !now.isBefore(partition.usedAt.plus(IDLE))) partition = null;
      if (partition == null) {
        partition = new Partition(window);
        Partition idle = partitions.put(window, partition);
        if (idle != null) evicted.add(idle);
      }
      partition.usedAt = now;
      // Least recently used first, so the scan stops at the first one worth keeping. This window is the last.
      var oldest = partitions.values().iterator();
      while (oldest.hasNext()) {
        Partition candidate = oldest.next();
        if (partitions.size() <= MAX_PARTITIONS && now.isBefore(candidate.usedAt.plus(IDLE))) break;
        oldest.remove();
        evicted.add(candidate);
      }
    }
    close(evicted);
    return partition;
  }

  private synchronized List<Partition> remove(Predicate<Window> matching) {
    List<Partition> removed = partitions.values().stream().filter(partition -> matching.test(partition.window)).toList();
    removed.forEach(partition -> partitions.remove(partition.window));
    return removed;
  }

  private void close(List<Partition> removed) {
    for (Partition partition : removed) {
      synchronized (partition) {
        partition.closed = true;
        receipts.keySet().removeAll(partition.claims.keySet());
        partition.claims.clear();
        partition.acknowledged.clear();
      }
    }
  }

  private List<Unit> available(Partition partition, Map<Unit, Key> keys) {
    expireClaims(partition);
    return keys.entrySet().stream()
      .filter(unit -> !unit.getValue().state.equals(partition.acknowledged.get(unit.getValue().section))
        && partition.claims.values().stream().noneMatch(claim -> claim.keys.contains(unit.getValue())))
      .map(Map.Entry::getKey).toList();
  }

  private void expireClaims(Partition partition) {
    Instant now = clock.instant();
    partition.claims.entrySet().removeIf(claim -> {
      boolean expired = !now.isBefore(claim.getValue().expiresAt);
      if (expired) receipts.remove(claim.getKey());
      return expired;
    });
  }

  /**
   * A section is identified by its text, which includes the headings above it, so a passage repeated word for word in one
   * memory counts as one here exactly as it does when a single answer is packed.
   */
  private static Key key(Unit unit) {
    var ref = unit.ref();
    String warnings = unit.warnings().stream().map(w -> w.disputeId() + "@" + w.versionId()).sorted().toList().toString();
    return new Key(new Section(ref.memoryId(), digest(ref.scope().ownerId(), unit.normalized())),
      digest(ref.revisions().toString(), unit.validity(), unit.source(), String.valueOf(unit.citation()), warnings,
        unit.stale().stream().map(ContextRenderer.Stale::key).sorted().toList().toString(),
        String.valueOf(unit.advice())));
  }

  private static String digest(String... parts) {
    return Hash.hash128(String.join("\0", parts));
  }
}
