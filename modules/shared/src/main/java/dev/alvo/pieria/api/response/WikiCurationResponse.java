package dev.alvo.pieria.api.response;

import java.time.Instant;
import java.util.List;

/** Why the wiki's topics are what they are: one entry per curation candidate or decided subject, by prior. */
public record WikiCurationResponse(List<Entry> entries) {

  /**
   * One subject's curation.
   *
   * @param title        the title the wiki shows, the decided one once a decision renamed the subject
   * @param name         the subject's raw resolved name, before curation
   * @param action       {@code topic}, {@code merge}, {@code child} or {@code drop}; null while undecided
   * @param decidedTitle the title the model gave the topic, null when it kept the subject's own
   * @param intoId       the topic a merge or child went into
   * @param intoTitle    that topic's title, null when it is no longer stored
   * @param waiting      true for a candidate due a new decision: none yet, one older than {@code recurateDays} or
   *                     without a time, or one whose {@code intoId} is no longer a candidate. Support growth and
   *                     name changes cannot be told from the stored, curated subjects, so a decision waiting for
   *                     either still reads as decided
   * @param state        what the subject became after the page budget and every merge and child chain:
   *                     {@code page}, {@code glossary} or {@code hidden}; a topic pushed over the budget, or a merge
   *                     or child whose chain ended undecided, shows here
   * @param parentId     the page a glossary subject sits under
   * @param parentTitle  that page's title, null when it is not stored
   */
  public record Entry(String id, String title, String name, double prior, int support, int places, double share,
                      String action, String decidedTitle, String intoId, String intoTitle, String reason,
                      Instant decidedAt, boolean waiting, String state, String parentId, String parentTitle) {}
}
