package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * The "Now" screen: what matters now, in four Eisenhower groups, read at one moment.
 *
 * @param asOf       the moment the screen was read at (ISO instant)
 * @param multiSpace true when the profile has sub-profiles, so each item names its owning space
 * @param waiting    memories still waiting for an importance assessment
 * @param failed     memories whose assessment gave up
 * @param groups     the groups in order 1 to 4, or only the one asked for
 */
public record NowResponse(String asOf, boolean multiSpace, long waiting, long failed, List<Group> groups) {

  /**
   * One Eisenhower group: 1 important and urgent, 2 important and not urgent, 3 urgent and not
   * important, 4 neither.
   *
   * @param count      every item in the group, not just this page
   * @param nextCursor the cursor of the next page of {@code group}, or null on the last page
   */
  public record Group(int group, String title, long count, List<Item> items, String nextCursor) {
  }

  /**
   * One memory on the screen.
   *
   * @param profile         the owning space; null unless {@code multiSpace}
   * @param sourceLabel     where a harvested memory came from; null for the person's own
   * @param importance      {@code high}, {@code normal} or {@code low}
   * @param importanceSetBy who set the importance: {@code model}, {@code rule} or {@code person}
   * @param anchor          the date the memory is about; null when it has none
   * @param urgency         the short phrase next to the memory, such as "in 3 days"; null when it has no date
   * @param days            days from the moment read to the anchor's reference day; null without a resolved date
   * @param reason          why the model judged it so; null when no model did
   * @param statedAt        the day the memory was stated (ISO date)
   * @param citation        the document the memory came from; omitted when it came from none
   * @param generatedBy     the model that assessed the memory; null when a rule did or none has yet
   * @param disputed        true when a person reported a conflict on it that is still open; omitted otherwise
   */
  public record Item(String memoryId, String content, String type, String profile, String sourceLabel,
                     String importance, String importanceSetBy, AnchorView anchor, String urgency, boolean urgent,
                     Integer days, String reason, boolean pinned, boolean dismissed, String statedAt,
                     @JsonInclude(JsonInclude.Include.NON_NULL) Citation citation, GeneratedBy generatedBy,
                     @JsonInclude(JsonInclude.Include.NON_NULL) Boolean disputed) {
  }

  /**
   * The date a memory is about.
   *
   * @param kind      {@code deadline} or {@code scheduled}
   * @param status    {@code resolved} or {@code unresolved}
   * @param precision {@code datetime}, {@code day}, {@code week}, {@code weekend}, {@code month} or {@code year}
   * @param phrase    the words the date came from; null when the person gave it
   * @param setBy     who set it: {@code model}, {@code rule} or {@code person}
   */
  public record AnchorView(String kind, String status, String value, String precision, String phrase,
                           String setBy) {
  }
}
