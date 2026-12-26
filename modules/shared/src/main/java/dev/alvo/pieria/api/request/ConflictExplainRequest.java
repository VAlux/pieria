package dev.alvo.pieria.api.request;

import dev.alvo.pieria.api.response.ConflictResponse;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Closes the conflict version {@code expectedVersionId} with an explanation; both assertions stay as they are. */
public record ConflictExplainRequest(@NotBlank String expectedVersionId,
                                     @NotBlank @Size(max = ConflictResponse.MAX_TEXT) String explanation) {
}
