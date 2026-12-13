package dev.alvo.pieria.api.response;

/**
 * Result of {@code PUT /v1/models/slots/{slot}}: the slot as saved, and whether part of the change
 * waits for a restart (an embedding model or width change).
 */
public record SlotUpdateResponse(SlotsResponse.SlotView slot, boolean restartRequired) {
}
