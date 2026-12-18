package dev.alvo.pieria.domain.memory;

import dev.alvo.pieria.api.response.MemoryOrigin;

import java.util.List;
import java.util.Set;

/**
 * Limits a recall by where memories came from. A non-empty {@code include} admits only those
 * sources, so it also leaves out the user's own memories unless {@code includeOwn} is set, which
 * admits them as well (with an empty {@code include}, own memories only); {@code exclude} hides
 * sources and wins over both. A derived memory (a cluster synthesis) has no origin of its own and is
 * judged by every source behind it, so it never passes a filter that would reject one of its
 * inputs. Ids are validated here because the store inlines them into SQL.
 */
public record SourceFilter(Set<String> include, Set<String> exclude, boolean ownOnly, boolean includeOwn) {

  public static final SourceFilter NONE = new SourceFilter(Set.of(), Set.of(), false, false);

  /** Only memories that were not harvested. */
  public static final SourceFilter OWN_ONLY = new SourceFilter(Set.of(), Set.of(), true, false);

  public SourceFilter {
    include = Set.copyOf(include);
    exclude = Set.copyOf(exclude);
    include.forEach(SourceFilter::requireValid);
    exclude.forEach(SourceFilter::requireValid);
  }

  public static SourceFilter of(List<String> include, List<String> exclude) {
    return new SourceFilter(
      include == null ? Set.of() : Set.copyOf(include),
      exclude == null ? Set.of() : Set.copyOf(exclude),
      false, false);
  }

  /** The person's own memories plus those from {@code sources}; with none, own memories only. */
  public static SourceFilter ownAnd(Set<String> sources) {
    return new SourceFilter(sources, Set.of(), false, true);
  }

  public boolean isEmpty() {
    return include.isEmpty() && exclude.isEmpty() && !ownOnly && !includeOwn;
  }

  /** Whether {@link #include} limits which sources pass; {@code includeOwn} limits them even when empty. */
  public boolean limitsSources() {
    return !include.isEmpty() || includeOwn;
  }

  /**
   * Whether a memory from {@code originSourceId} passes; null means it is not harvested.
   */
  public boolean admits(String originSourceId) {
    if (ownOnly) {
      return originSourceId == null;
    }
    if (originSourceId != null && exclude.contains(originSourceId)) {
      return false;
    }
    if (originSourceId == null) {
      return includeOwn || include.isEmpty();
    }
    return !limitsSources() || include.contains(originSourceId);
  }

  /**
   * Whether a memory passes, judging a derived memory by every source behind it. A null
   * {@code derivation} means the memory is not derived and is judged by its own origin.
   */
  public boolean admits(String originSourceId, Derivation derivation) {
    if (derivation == null) {
      return admits(originSourceId);
    }
    if (ownOnly) {
      return derivation.sources().isEmpty();
    }
    if (derivation.sources().stream().anyMatch(exclude::contains)) {
      return false;
    }
    if (!limitsSources()) {
      return true;
    }
    if (!include.containsAll(derivation.sources())) {
      return false;
    }
    // Without includeOwn the filter names outside sources only, so the synthesis must rest on them alone.
    return includeOwn || (!derivation.ownInputs() && !derivation.sources().isEmpty());
  }

  private static void requireValid(String id) {
    if (!id.matches(MemoryOrigin.SOURCE_ID_REGEX)) {
      throw new IllegalArgumentException("invalid source id: " + id);
    }
  }
}
