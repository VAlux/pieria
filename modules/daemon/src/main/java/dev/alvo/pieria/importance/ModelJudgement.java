package dev.alvo.pieria.importance;

import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.Importance;

/**
 * What the model said about one memory. The phrase is the text the model quoted from the memory,
 * not a date: Java resolves it afterwards.
 *
 * @param phrase {@code ""} when the anchor is {@link AnchorKind#NONE}
 * @param reason the model's short reason, or null when it gave none
 */
public record ModelJudgement(Importance importance, AnchorKind anchorKind, String phrase, String reason) {
}
