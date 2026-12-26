package dev.alvo.pieria.importance;

import dev.alvo.pieria.api.response.Citation;
import dev.alvo.pieria.api.response.GeneratedBy;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.Importance;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * The Now screen as the daemon reads it; the controller converts it into the wire response.
 *
 * @param asOf       the moment it was read at
 * @param multiSpace whether the profile has sub-profiles, so items name their owning space
 * @param waiting    memories still waiting for an assessment
 * @param failed     memories whose assessment gave up
 */
public record NowView(Instant asOf, boolean multiSpace, long waiting, long failed, List<GroupView> groups) {

  /** One group, 1 to 4, with its total and one page of its items. */
  public record GroupView(int group, String title, long count, List<ItemView> items, String nextCursor) {
  }

  /**
   * One memory with the judgements in force.
   *
   * @param profile         the owning space's name; null unless the screen is multi-space
   * @param sourceLabel     where a harvested memory came from; null for the person's own
   * @param importanceSetBy {@code model}, {@code rule} or {@code person}
   * @param anchor          the date in force; {@link Anchor#NONE} when there is none
   * @param anchorSetBy     {@code model}, {@code rule} or {@code person}
   * @param urgency         the short phrase next to the memory; null when it has no date
   * @param reason          the model's reason; null when no model judged it
   * @param statedOn        the day the memory was stated; null when unknown
   * @param citation        the document the memory came from; null when it came from none
   * @param generatedBy     the model that assessed the memory; null when a rule did or none has yet
   * @param disputed        whether a person reported a conflict on it that is still open
   */
  public record ItemView(String memoryId, String content, String type, String profile, String sourceLabel,
                         Importance importance, String importanceSetBy, Anchor anchor, String anchorSetBy,
                         String urgency, boolean urgent, Integer days, String reason, boolean pinned,
                         boolean dismissed, LocalDate statedOn, Citation citation, GeneratedBy generatedBy,
                         boolean disputed) {
  }
}
