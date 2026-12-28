package dev.alvo.pieria.api.request;

import jakarta.validation.constraints.NotBlank;

/**
 * Body of POST /v1/profiles/{name}/dependencies/{id}/review. Both ids name what the person was shown, so a change made
 * meanwhile is refused with 409 instead of being accepted unseen.
 *
 * @param action {@code confirm} accepts the target as it is now, {@code relink} points at {@code target} instead, and
 *               {@code detach} ends the link; none of them changes the memory
 * @param target the new target's {@code ref}; only for {@code relink}
 */
public record DependencyReviewRequest(@NotBlank String action, @NotBlank String expectedVersionId,
                                      @NotBlank String expectedObservationId, String target) {
}
