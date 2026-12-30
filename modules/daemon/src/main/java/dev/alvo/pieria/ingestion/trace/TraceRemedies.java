package dev.alvo.pieria.ingestion.trace;

import dev.alvo.pieria.api.request.TraceStatus;
import dev.alvo.pieria.domain.trace.TraceApplicability;
import dev.alvo.pieria.storage.CodeIndexStore;
import dev.alvo.pieria.tools.CommandScope;
import dev.alvo.pieria.tools.CommandSignature;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Checks the calls a recipe cites against the batch the model read. The model's word alone supports nothing. */
final class TraceRemedies {

  /** What one recipe turned out to be. {@code success} is the call that proved it, or null. */
  record Assessed(TraceApplicability applicability, TraceEvent success) {
  }

  private final CodeIndexStore codeIndex;

  TraceRemedies(CodeIndexStore codeIndex) {
    this.codeIndex = codeIndex;
  }

  /**
   * @param events   the batch exactly as it was numbered for the model, from 1
   * @param outcomes the outcome memory of each event, by event id
   * @return null for a recipe that cites nothing, which is ordinary knowledge without conditions
   */
  Assessed assess(String profileId, TraceRecipe recipe, List<TraceEvent> events, Map<String, String> outcomes) {
    if (recipe.evidence().isEmpty()) return null;
    String signature = CommandSignature.of("Bash", recipe.command());
    Assessed unsupported = new Assessed(TraceApplicability.unsupported(signature), null);
    if (recipe.evidence().size() != 2 || recipe.evidence().stream().anyMatch(n -> n < 1 || n > events.size())) return unsupported;
    int first = recipe.evidence().get(0), second = recipe.evidence().get(1);
    TraceEvent failure = events.get(first - 1), success = events.get(second - 1);
    if (first >= second || success.occurredAt().isBefore(failure.occurredAt())
      || failure.status() != TraceStatus.FAILURE || success.status() != TraceStatus.SUCCESS
      || !failure.signature().equals(signature) || !success.signature().equals(signature)) {
      return unsupported;
    }
    // One signature can stand for two commands, because it keeps only the first words.
    CommandScope scope = CommandScope.of(failure.args());
    if (!scope.equals(CommandScope.of(success.args()))) return unsupported;
    String failedId = outcomes.get(failure.id()), succeededId = outcomes.get(success.id());
    if (failedId == null || succeededId == null) return unsupported;
    String module = scope.module() == null ? null : codeIndex.canonicalModule(profileId, scope.module());
    String role = Objects.equals(failure.role(), success.role()) ? success.role() : null;
    return new Assessed(new TraceApplicability(signature, module, scope.stack(), FailureClassifier.classify(failure), role,
      List.of(failedId, succeededId)), success);
  }
}
