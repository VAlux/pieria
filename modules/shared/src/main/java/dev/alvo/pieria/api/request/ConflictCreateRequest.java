package dev.alvo.pieria.api.request;

import dev.alvo.pieria.api.response.ConflictResponse;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Reports that two assertion revisions of one space disagree. The order of the two does not matter. */
public record ConflictCreateRequest(@NotBlank String leftRevisionId, @NotBlank String rightRevisionId,
                                    @NotBlank @Size(max = ConflictResponse.MAX_TEXT) String reason) {
}
