package dev.alvo.pieria.api.request;

/**
 * Body of {@code PUT /v1/models/slots/{slot}}. A {@code null} primary or fallback keeps the saved one;
 * {@code clearFallback} removes the fallback. A primary or fallback that is given replaces the saved
 * one in full: efforts and prices left out take the shipped defaults, not the replaced values. Changing the embedding primary to another model or width
 * re-embeds every memory after the next restart, so it needs {@code acknowledgeReembed}.
 */
public record SlotUpdateRequest(SlotAssignmentRequest primary, SlotAssignmentRequest fallback, Boolean clearFallback,
                                Boolean acknowledgeReembed) {
}
