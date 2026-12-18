package dev.alvo.pieria.api.request;

/** Body of PATCH /v1/profiles/{name}/documents/{id}. A null field keeps its current value. */
public record UpdateDocumentRequest(Boolean synthesis) {
}
