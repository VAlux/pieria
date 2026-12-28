package dev.alvo.pieria.api.request;

import jakarta.validation.constraints.NotBlank;

/**
 * Body of POST /v1/profiles/{name}/memories/{id}/dependencies: the assertion revision, as the person saw it, rests on
 * {@code target}, a {@code ref} from GET /v1/profiles/{name}/dependencies/targets.
 */
public record DependencyCreateRequest(@NotBlank String revisionId, @NotBlank String target) {
}
