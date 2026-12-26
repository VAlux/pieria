package dev.alvo.pieria.api.request;

import dev.alvo.pieria.api.response.ConflictResponse;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Opens the explained conflict version {@code expectedVersionId} again for a new reason. */
public record ConflictReopenRequest(@NotBlank String expectedVersionId,
                                    @NotBlank @Size(max = ConflictResponse.MAX_TEXT) String reason) {
}
