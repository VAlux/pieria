package dev.alvo.pieria.harvest;

import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.TemporalConflictException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * The memories of one ingest session that came from its source, as opposed to text the user wrote.
 * Harvested items and dropped documents both keep their memories in a session of their own, both
 * forget that session without taking the user's corrections with it, and both keep a correction in
 * force when the source is extracted again.
 */
public final class SessionMemories {

  private static final Logger log = LoggerFactory.getLogger(SessionMemories.class);

  private SessionMemories() {
  }

  /** Forgets every live memory of the session except those that only exist as the user's corrections. */
  public static void forgetExceptCorrections(MemoryStore store, String profileId, String sessionId) {
    store.activeMemoryIdsInSession(profileId, sessionId).stream()
      .filter(memoryId -> !isUsersOwnText(store, profileId, memoryId))
      .forEach(memoryId -> store.forgetMemory(profileId, memoryId));
  }

  /**
   * Whether this memory only exists because the user corrected another one. A correction stores its
   * text as a new memory in the same session, so the first revision of that memory corrects another one. The source
   * may say the same later, which makes the words no less the user's.
   */
  public static boolean isUsersOwnText(MemoryStore store, String profileId, String memoryId) {
    List<RevisionResponse> own = store.revisions(profileId, memoryId).stream()
      .filter(revision -> revision.memoryId().equals(memoryId))
      .toList();
    return !own.isEmpty() && own.getFirst().corrects() != null;
  }

  /** The revision currently recorded, not invalidated and with open validity. */
  public static boolean inForce(RevisionResponse revision) {
    return revision.recordedTo() == null && !revision.invalidated() && revision.validTo() == null;
  }

  /**
   * Re-extracting a sentence the user corrected adds a new assertion of the original wording. Ending
   * every in-force assertion of a corrected, re-produced memory that is not among {@code known} (the
   * assertions in force before the extraction) keeps an edit elsewhere in the source from bringing back
   * what the user removed.
   *
   * @param corrected the memories the user has changed since they were extracted
   * @param known     assertion ids in force before the extraction
   * @param produced  the memories the extraction stored
   * @param at        when the new assertions end
   */
  public static void keepCorrections(MemoryStore store, String profileId, Set<String> corrected, Set<String> known,
                                     Set<String> produced, Instant at) {
    for (String memoryId : corrected) {
      if (!produced.contains(memoryId)) {
        continue;
      }
      store.revisions(profileId, memoryId).stream()
        .filter(SessionMemories::inForce)
        .filter(revision -> !known.contains(revision.assertionId()))
        .forEach(revision -> {
          try {
            store.revise(profileId, memoryId,
              new RevisionRequest(revision.assertionId(), revision.revisionId(), null, null, null, at.toString()));
          } catch (TemporalConflictException e) {
            log.debug("memory {} changed while its correction was being kept", memoryId);
          }
        });
    }
  }
}
