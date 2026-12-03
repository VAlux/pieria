package dev.alvo.pieria.importance;

import java.time.LocalDate;

/**
 * One memory handed to the importance assessment.
 *
 * @param type        the memory type, e.g. {@code fact}
 * @param content     the memory's text
 * @param statedOn    the day the memory was stated, or null when unknown
 * @param sourceLabel {@code MemoryOrigin.renderLabel()} for a harvested memory, else null
 */
public record AssessmentItem(String type, String content, LocalDate statedOn, String sourceLabel) {

  public boolean harvested() {
    return sourceLabel != null;
  }
}
