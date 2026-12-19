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
   * @param waiting      true for a candidate that has no decision yet
   */
  public record Entry(String id, String title, String name, double prior, int support, int places, double share, String action,
                      String decidedTitle, String intoId, String intoTitle, String reason, Instant decidedAt,
                      boolean waiting) {}
}
