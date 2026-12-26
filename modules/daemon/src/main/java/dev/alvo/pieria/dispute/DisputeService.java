package dev.alvo.pieria.dispute;

import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Reports, lists, explains and reopens disputes in one named profile. A child's disputes are never listed or changed
 * through its parent: a reader of both sees which profile owns one and acts there.
 */
@Service
public class DisputeService {

  public static final int MAX_LIMIT = 200;

  private final MemoryStore store;

  public DisputeService(MemoryStore store) {
    this.store = store;
  }

  /** One page and the opaque position of the next; {@code nextCursor} is null on the last. */
  public record Listing(java.util.List<Dispute> disputes, String nextCursor) {
  }

  public Dispute.Opened open(String profile, String leftRevisionId, String rightRevisionId, String reason) {
    return store.openDispute(profileId(profile), leftRevisionId, rightRevisionId, reason.strip());
  }

  public Dispute explain(String profile, String id, String expectedVersionId, String explanation) {
    return store.explainDispute(profileId(profile), id, expectedVersionId, explanation.strip());
  }

  public Dispute reopen(String profile, String id, String expectedVersionId, String reason) {
    return store.reopenDispute(profileId(profile), id, expectedVersionId, reason.strip());
  }

  public Listing list(String profile, String state, String memoryId, String cursor, int limit, String asOf,
                      String knownAsOf, SourceFilter filter) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
    }
    Dispute.State wanted = Dispute.State.fromWire(state);
    Long before = decode(cursor);
    String profileId = profileId(profile);
    var snapshot = store.temporalSnapshot(asOf, knownAsOf);
    Dispute.Page page = store.atSourceFilter(filter,
      () -> store.disputes(profileId, wanted, memoryId, before, limit, snapshot));
    return new Listing(page.disputes(), page.nextSequence() == null ? null : encode(page.nextSequence()));
  }

  /** @throws NotFoundException also when either side is hidden at the requested time or by the filter */
  public Dispute.History read(String profile, String id, String asOf, String knownAsOf, SourceFilter filter) {
    String profileId = profileId(profile);
    var snapshot = store.temporalSnapshot(asOf, knownAsOf);
    return store.atSourceFilter(filter, () -> store.dispute(profileId, id, snapshot))
      .orElseThrow(() -> NotFoundException.conflict(id));
  }

  private String profileId(String name) {
    return store.findProfile(name).orElseThrow(() -> NotFoundException.profile(name)).id();
  }

  private static String encode(long sequence) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(Long.toString(sequence).getBytes(StandardCharsets.UTF_8));
  }

  private static Long decode(String cursor) {
    if (cursor == null || cursor.isBlank()) {
      return null;
    }
    try {
      return Long.valueOf(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("invalid conflict cursor");
    }
  }
}
