package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * Two assertions a person reported as disagreeing. Both stay valid evidence: a conflict never picks a side.
 *
 * @param profile  the space that owns the conflict, and the only one it can be explained or reopened in
 * @param state    {@code open} or {@code explained}
 * @param version  the version current at the time read; its id is what an explain or reopen must name
 * @param versions every version known at the time read, oldest first; only when one conflict is read
 */
public record ConflictResponse(String id, String profile, String state, Version version, Side left, Side right,
                               @JsonInclude(JsonInclude.Include.NON_NULL) List<Version> versions) {

  public static final int MAX_TEXT = 1000;

  /**
   * One side as it reads at the requested time.
   *
   * @param excerpt  the assertion's text, shortened to 1,000 characters
   * @param origin   the outside source it came from; null for the person's own
   * @param citation the document it came from; null when it came from none
   */
  public record Side(String memoryId, String revisionId, String type, String excerpt, MemoryOrigin origin,
                     Citation citation, Instant validFrom, Instant validTo) {}

  /**
   * One append-only version.
   *
   * @param action      {@code open}, {@code explain} or {@code reopen}
   * @param explanation set only on an {@code explain} version, which keeps the reason it answers
   * @param recordedTo  when a later version replaced it; null while it is the latest known
   */
  public record Version(String id, String action, String author, String reason, String explanation,
                        Instant recordedFrom, Instant recordedTo) {}

  /** An open conflict attached to generated or recalled material, and the memories in it that the conflict touches. */
  public record Notice(List<String> memoryIds, ConflictResponse conflict) {}
}
