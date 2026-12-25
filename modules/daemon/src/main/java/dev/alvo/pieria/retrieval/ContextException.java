package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.request.ContextRequest;

/** Actionable errors without a partial context. */
public final class ContextException extends RuntimeException {
  private final Integer minimumBudget;
  private final String original;

  private ContextException(String message, Integer minimumBudget, String original) {
    super(message);
    this.minimumBudget = minimumBudget;
    this.original = original;
  }

  static ContextException expired() {
    return new ContextException("Context handle expired", null, null);
  }

  static ContextException budget(int minimum, ContextHandles.Reference ref) {
    String original = minimum > ContextRequest.MAX_BUDGET && ref != null
      ? "/v1/profiles/" + ref.scope().owner() + "/memories/" + ref.memoryId() : null;
    return new ContextException("Context requires at least " + minimum + " tokens", minimum, original);
  }

  public Integer minimumBudget() { return minimumBudget; }
  public String original() { return original; }
}
