package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * One change at an outside source.
 *
 * @param part       the turn or document part that changed; empty for the whole item
 * @param state      new, changed, reprocessed, converged, disputed or gone
 * @param pending    whether a person still has to decide
 * @param updates    how many versions of the source this change covers
 * @param resolution how a comparison ended: keep, revise, flag, converged, withdrawn or source_removed
 * @param memoryId   the person's correction the change is about, if it is about one
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SourceChangeResponse(String id, String sourceId, String item, String part, String state, boolean pending,
                                   int updates, Instant recordedAt, Instant updatedAt, String resolution, String memoryId) {

  /** One page: what waits for a decision first, then the newest. */
  public record Page(List<SourceChangeResponse> changes, String nextCursor) {
  }

  /** What a memory says, from the revision history. {@code holds} is false once it was ended or replaced. */
  public record Statement(String memoryId, String revisionId, String content, Instant date, boolean holds) {
  }

  /**
   * The change with what the source said before, what it says now and what the person says.
   *
   * @param previousAvailable false when the source's earlier words were forgotten
   * @param current           the person's correction; absent for a change that is about none
   * @param version           names this exact comparison; a preview must send it back. Absent once decided
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Comparison(SourceChangeResponse change, List<Statement> previous, boolean previousAvailable,
                           List<Statement> latest, Statement current, String url, String version) {
  }

  /** What an action would do. Nothing was written. */
  public record Preview(String action, List<String> effects, String previewToken) {
  }

  /** @param conflictId the conflict a flag opened */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Applied(String action, String memoryId, String revisionId, String conflictId) {
  }

  /** Counts for one source since an instant; {@code pending} counts all that wait, however old. */
  public record Counts(String sourceId, int added, int changed, int disputed, int gone, int itemsDeleted, int pending) {
  }
}
