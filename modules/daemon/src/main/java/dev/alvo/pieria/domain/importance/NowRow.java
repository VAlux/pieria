package dev.alvo.pieria.domain.importance;

import dev.alvo.pieria.domain.memory.Memory;

/**
 * One memory on the Now screen with its owning space and judgements.
 *
 * @param assessment null when the memory has not been assessed
 * @param attention  null when the person has not corrected it
 */
public record NowRow(Memory memory, String profileId, String profileName, Assessment assessment,
                     Attention attention) {
}
