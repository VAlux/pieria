package dev.alvo.pieria.api.request;

import jakarta.validation.constraints.NotBlank;

/** Body of {@code POST /v1/profiles/{name}/documents/link}. */
public record DocumentLinkRequest(@NotBlank String url) {
}
