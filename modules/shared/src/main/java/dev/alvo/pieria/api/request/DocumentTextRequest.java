package dev.alvo.pieria.api.request;

import jakarta.validation.constraints.NotBlank;

/**
 * Body of {@code POST /v1/profiles/{name}/documents/text}.
 *
 * @param title optional; the text's first line when blank
 * @param own   true when the text is the person's own; null or false (the default) for outside content
 */
public record DocumentTextRequest(@NotBlank String text, String title, Boolean own) {
}
