package dev.alvo.pieria.model.usage;

import dev.alvo.pieria.model.slots.ServedBy;

/**
 * One tier's usage under one serving member, with the cost priced when the calls were recorded.
 */
public record UsageLine(InferenceTier tier, ServedBy servedBy, TierUsage usage, double cost) {
}
