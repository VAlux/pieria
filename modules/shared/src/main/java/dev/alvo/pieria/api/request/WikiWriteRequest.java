package dev.alvo.pieria.api.request;

/**
 * Body of {@code POST /wiki/pages/{id}/write}.
 *
 * @param use {@code primary} or {@code fallback} to force the big slot's member, null to let the slot choose
 */
public record WikiWriteRequest(String use) {}
