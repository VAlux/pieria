package dev.alvo.pieria.api.request;

/**
 * Asks for a page's article. {@code use} is {@code primary} or {@code fallback} to write it with that
 * member of the big slot even when the stored article already covers the same evidence; {@code null}
 * lets the slot choose and reuses a matching article.
 */
public record WikiEvaluateRequest(Long expectedDescriptorRevision,String expectedVersionId,String intent,String use) {}
