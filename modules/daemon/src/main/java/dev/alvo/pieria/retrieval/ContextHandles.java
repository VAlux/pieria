package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;

/** Only the exact owner in the original subtree can be reopened. No query, body or payload is retained. */
final class ContextHandles {
  record Scope(String rootId, String ownerId, String owner, boolean showOwner, TemporalSnapshot snapshot,
               SourceFilter filter) {}
  record Reference(Scope scope, String memoryId, List<String> revisions, int index) {}
  private record Entry(Reference reference, Instant expiresAt) {}

  private static final int CAPACITY = 8192;
  private static final Duration LIFETIME = Duration.ofMinutes(15);
  private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();
  private final SecureRandom random = new SecureRandom();
  private final Clock clock;

  ContextHandles(Clock clock) {
    this.clock = clock;
  }

  // Fixed-width decimal groups keep the token cost stable across identical requests.
  String generate() {
    StringBuilder id = new StringBuilder(30);
    for (int i = 0; i < 30; i++) id.append(random.nextInt(10));
    return id.toString();
  }

  synchronized void save(String handle, Reference ref) {
    // Opening a handle does not extend its lifetime.
    entries.putIfAbsent(handle, new Entry(ref, clock.instant().plus(LIFETIME)));
    if (entries.size() > CAPACITY) entries.pollFirstEntry();
  }

  synchronized Reference resolve(String handle, String rootId) {
    Entry entry = entries.get(handle);
    if (entry == null || !entry.reference.scope.rootId.equals(rootId)) throw hidden();
    if (!clock.instant().isBefore(entry.expiresAt)) {
      entries.remove(handle);
      throw ContextException.expired();
    }
    return entry.reference;
  }

  static NotFoundException hidden() {
    return new NotFoundException("Context handle not found");
  }
}
