package dev.alvo.pieria.freshness;

import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.freshness.Dependency.Action;
import dev.alvo.pieria.domain.freshness.Dependency.Outcome;
import dev.alvo.pieria.domain.freshness.Dependency.Request;
import dev.alvo.pieria.domain.freshness.Dependency.State;
import dev.alvo.pieria.domain.freshness.Dependency.Suggestion;
import dev.alvo.pieria.domain.freshness.Dependency.Target;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Links claims to what they rest on and reviews those links, in one named profile. A child's links are neither listed nor
 * changed through its parent. Nothing here changes a memory, its validity or its ranking.
 */
@Service
public class FreshnessService {

  public static final int MAX_LIMIT = 200;
  private static final int TARGETS = 10;
  private static final int BATCH = 500;

  private final MemoryStore store;

  public FreshnessService(MemoryStore store) {
    this.store = store;
  }

  /** One page, newest link first, and the position of the next; null on the last. */
  public record Listing(List<Dependency> dependencies, String nextCursor) {
  }

  public Listing list(String profile, List<String> states, String cursor, int limit, String asOf, String knownAsOf,
                      SourceFilter filter) {
    requireLimit(limit);
    Set<State> wanted = EnumSet.noneOf(State.class);
    states.forEach(state -> wanted.add(State.fromWire(state)));
    long before = position(cursor);
    String profileId = profileId(profile);
    var snapshot = store.temporalSnapshot(asOf, knownAsOf);
    List<Dependency> found = store.atSourceFilter(filter, () -> store.dependencies(profileId, snapshot)).reversed().stream()
      .filter(d -> wanted.contains(d.state()) && d.opened() < before).limit(limit + 1L).toList();
    return found.size() <= limit ? new Listing(found, null)
      : new Listing(found.subList(0, limit), Long.toString(found.get(limit - 1).opened()));
  }

  /** The memory's links, worst first. */
  public List<Dependency> ofMemory(String profile, String memoryId, String asOf, String knownAsOf, SourceFilter filter) {
    String profileId = profileId(profile);
    var snapshot = store.temporalSnapshot(asOf, knownAsOf);
    return store.atSourceFilter(filter, () -> store.dependenciesOf(List.of(memoryId), snapshot)).stream()
      .filter(d -> d.profileId().equals(profileId)).sorted(Comparator.comparing(Dependency::state)).toList();
  }

  public Dependency.Attached attach(String profile, String memoryId, String revisionId, String target) {
    return store.attachDependency(profileId(profile), memoryId, revisionId, Target.fromRef(target));
  }

  /** Empty after a detach. */
  public Optional<Dependency> review(String profile, String id, String action, String expectedVersionId,
                                     String expectedObservationId, String target) {
    Action wanted = Action.review(action);
    if ((wanted == Action.RELINK) != (target != null)) {
      throw new IllegalArgumentException("target is required for relink and only allowed there");
    }
    return store.reviewDependency(profileId(profile), id, wanted, expectedVersionId, expectedObservationId,
      target == null ? null : Target.fromRef(target));
  }

  /** What matches {@code text}; without any, what the memory itself points at. */
  public List<Target> targets(String profile, String text, String memoryId, SourceFilter filter) {
    String profileId = profileId(profile);
    boolean search = text != null && !text.isBlank();
    if (!search && memoryId == null) {
      return List.of();
    }
    return store.atSourceFilter(filter, () -> search ? store.dependencyTargets(profileId, text, TARGETS)
      : store.suggestedDependencyTargets(profileId, memoryId, TARGETS));
  }

  /** {@code nextCursor} is null on the last page. */
  public record Suggestions(List<Suggestion> items, String nextCursor) {
  }

  /**
   * Code that the space's own memories name, newest memory first. It is worked out from the text on each call and links
   * nothing. A memory's suggestions stay on one page, so a page may hold a few more than {@code limit}.
   */
  public Suggestions suggestions(String profile, String cursor, int limit) {
    requireLimit(limit);
    long before = position(cursor);
    String profileId = profileId(profile);
    var index = store.dependencyIndex(profileId);
    var matcher = new DependencyMatcher(index.files(), index.symbols());
    List<Suggestion> items = new ArrayList<>();
    while (true) {
      var batch = store.dependencyCandidates(profileId, before, BATCH);
      if (batch.isEmpty()) {
        return new Suggestions(items, null);
      }
      for (var memory : batch) {
        if (items.size() >= limit) {
          return new Suggestions(items, Long.toString(before));
        }
        items.addAll(store.undecidedDependencies(profileId, memory, matcher.match(memory.content())));
        before = memory.position();
      }
    }
  }

  /** One outcome per request, in order. */
  public List<Outcome> attachAll(String profile, List<Request> requests) {
    return store.attachDependencies(profileId(profile), requests);
  }

  public void dismiss(String profile, List<Request> requests) {
    store.dismissDependencies(profileId(profile), requests);
  }

  private static void requireLimit(int limit) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
    }
  }

  private String profileId(String name) {
    return store.findProfile(name).orElseThrow(() -> NotFoundException.profile(name)).id();
  }

  private static long position(String cursor) {
    try {
      return cursor == null || cursor.isBlank() ? Long.MAX_VALUE : Long.parseLong(cursor);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("invalid freshness cursor");
    }
  }
}
