package dev.alvo.pieria.source;

import dev.alvo.pieria.api.request.SourceChangeRequest;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.SourceChangeResponse;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** What changed at the outside sources of one named profile, and a person's decisions about it. No agent tool reaches this. */
@Service
public class SourceChangeService {

  private static final int MAX_LIMIT = 200;
  private static final Duration PERIOD = Duration.ofDays(7);
  private static final Set<String> STATES = Set.of("new", "changed", "reprocessed", "converged", "disputed", "gone");

  private final MemoryStore store;

  public SourceChangeService(MemoryStore store) {
    this.store = store;
  }

  public SourceChangeResponse.Page list(String profile, String source, List<String> states, Boolean pending, String from, String to,
                                        String cursor, int limit) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
    }
    if (source != null && !source.matches(MemoryOrigin.SOURCE_ID_REGEX)) {
      throw new IllegalArgumentException("invalid source id");
    }
    List<String> wanted = states == null ? List.of() : states;
    if (!STATES.containsAll(wanted)) {
      throw new IllegalArgumentException("state must be one of new, changed, reprocessed, converged, disputed, gone");
    }
    if (cursor != null && !cursor.matches("[01]:\\d{1,18}")) {
      throw new IllegalArgumentException("invalid cursor");
    }
    return store.sourceChanges(profileId(profile), source, wanted, pending, instant(from), instant(to), cursor, limit);
  }

  /** Without {@code since}, the last seven days. */
  public List<SourceChangeResponse.Counts> counts(String profile, String since) {
    Instant from = instant(since);
    return store.sourceChangeCounts(profileId(profile), from == null ? Instant.now().minus(PERIOD) : from);
  }

  public SourceChangeResponse.Comparison compare(String profile, String id) {
    return store.sourceChange(profileId(profile), id);
  }

  public SourceChangeResponse.Preview preview(String profile, String id, SourceChangeRequest request) {
    return store.previewSourceChange(profileId(profile), id, request);
  }

  public SourceChangeResponse.Applied apply(String profile, String id, SourceChangeRequest request) {
    if (request.previewToken() == null || request.previewToken().isBlank()) {
      throw new IllegalArgumentException("previewToken is required");
    }
    return store.applySourceChange(profileId(profile), id, request);
  }

  private String profileId(String name) {
    return store.findProfile(name).orElseThrow(() -> NotFoundException.profile(name)).id();
  }

  private static Instant instant(String value) {
    return value == null || value.isBlank() ? null : TemporalSnapshot.parse(value);
  }
}
