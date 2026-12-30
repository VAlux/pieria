package dev.alvo.pieria.ingestion.trace;

import java.util.List;

/**
 * One procedural statement the model derived from a trace sequence, together with the command it
 * is about.
 *
 * <p>The command matters as much as the statement: it is what the topic key is computed from, so a
 * changed recipe for the same command supersedes rather than accumulating. Asking the model for the
 * command alongside the prose is cheaper and far more reliable than trying to recover it from the
 * sentence afterwards.
 *
 * @param command   the invocation the statement is about, e.g. {@code ./gradlew test}
 * @param statement the durable declarative sentence
 * @param evidence  for a remedy, the log numbers of the failed call and of the later success. Only a claim until
 *                  {@link TraceRemedies} has checked it; empty for ordinary knowledge
 */
public record TraceRecipe(String command, String statement, List<Integer> evidence) {

  public TraceRecipe {
    evidence = evidence == null ? List.of() : List.copyOf(evidence);
  }

  public TraceRecipe(String command, String statement) {
    this(command, statement, List.of());
  }
}
