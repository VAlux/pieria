package dev.alvo.pieria.evaluation.context;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.alvo.pieria.evaluation.context.ContextScorer.Fact;
import dev.alvo.pieria.evaluation.context.ContextScorer.Score;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/** Everything one run of the suite measured. The JSON file is this record; the page is rendered from it. */
public record ContextReport(String schema, String generatedAt, Setup setup, List<Summary> summaries, List<Result> results,
                            List<Latency> latencies, @JsonInclude(JsonInclude.Include.NON_NULL) Comparison comparison) {
  static final String SCHEMA = "pieria-context-eval/1";

  /** What a result depends on. {@code models} is the stub's name, or the provider-backed slots of an experiment. */
  public record Setup(String commit, int corpusVersion, String corpusDigest, String split, List<Integer> budgets, String tokenizer,
                      boolean deterministic, Map<String, String> models, Map<String, String> settings, String machine) {}

  /** A rate that keeps its counts. With nothing to count it is not a zero but absent. */
  public record Ratio(int hits, int of) {
    @JsonProperty
    public Double rate() {
      return of == 0 ? null : (double) hits / of;
    }

    boolean below(Ratio other) {
      return (long) hits * other.of < (long) other.hits * of;
    }

    @Override
    public String toString() {
      return of == 0 ? "n/a" : String.format(Locale.ROOT, "%.1f%% (%d/%d)", 100.0 * hits / of, hits, of);
    }
  }

  /** How a case's budget was chosen. Only {@code BUDGET} cases count towards the rates. */
  public enum Kind {BUDGET, EXACT, BELOW_EXACT}

  /**
   * One question at one budget.
   *
   * @param due             in a session: the facts the window should have by now, and {@code received} those it has
   * @param later           a later question of the same window, where a repeat is possible
   * @param repeatedTokens  what unchanged text the window had confirmed cost again
   * @param complete        the same turn without session delivery, for its repeat cost; null outside a later turn
   * @param packing         whole memories in the same order; null when nothing was packed
   * @param recallTokens    the size of the unbounded recall response to the same question; null when not asked
   */
  public record Result(String scenario, String category, String partition, int step, String question, Kind kind, int budget,
                       String outcome, boolean positive, int tokens, Score score, Integer due, Integer received, boolean later,
                       int repeatedTokens, Repeat complete, Packing packing, Integer recallTokens, double millis, String text) {
    /** Names the case in every run at the same budgets. */
    public String key() {
      return scenario + "#" + step + "@" + budget;
    }
  }

  public record Repeat(int repeatedTokens, int tokens) {}

  public record Packing(int tokens, List<Fact> facts, String text) {}

  /** The rates of one partition and budget. {@code category} is null for the whole partition. */
  public record Summary(String partition, String category, int budget, int cases, Ratio factRecall, Ratio qualifiedRecall,
                        Ratio baselineFactRecall, Ratio baselineQualifiedRecall, Ratio conflictCoverage, Ratio freshnessCoverage,
                        Ratio repeatCost, Ratio completeRepeatCost, Ratio sessionCoverage, Ratio outcomes, int exposureErrors,
                        int failures, long tokens, long baselineTokens, long recallTokens) {}

  /** @param condition e.g. {@code warm, 1500 tokens}; {@code timeouts} are not in the percentiles */
  public record Latency(String condition, int requests, int timeouts, Double p50Millis, Double p95Millis) {}

  /** Against a frozen or earlier run of the same corpus. {@code verdict} says whether the change may be promoted. */
  public record Comparison(String against, List<BudgetChange> budgets, List<CaseChange> cases, boolean noLoss, boolean gain,
                           String verdict) {}

  public record BudgetChange(int budget, Ratio before, Ratio after, long tokensBefore, long tokensAfter) {}

  public record CaseChange(String key, List<String> lost, List<String> gained, int tokensBefore, int tokensAfter,
                           boolean reordered, String textBefore) {}

  /** The failures of every case, each with the case it belongs to. */
  public List<String> failures() {
    return results.stream().flatMap(result -> result.score.failures().stream().map(failure -> result.key() + " " + failure)).toList();
  }

  static List<Summary> summarize(List<Result> results) {
    List<Summary> summaries = new ArrayList<>();
    List<Result> counted = results.stream().filter(result -> result.kind == Kind.BUDGET).toList();
    for (String partition : counted.stream().map(Result::partition).distinct().toList()) {
      for (int budget : counted.stream().map(Result::budget).distinct().sorted().toList()) {
        List<Result> cases = counted.stream().filter(result -> result.partition.equals(partition) && result.budget == budget).toList();
        if (cases.isEmpty()) continue;
        summaries.add(summary(partition, null, budget, cases));
        cases.stream().map(Result::category).distinct().forEach(category -> summaries.add(summary(partition, category, budget,
          cases.stream().filter(result -> result.category.equals(category)).toList())));
      }
    }
    return summaries;
  }

  private static Summary summary(String partition, String category, int budget, List<Result> cases) {
    List<Result> packed = cases.stream().filter(result -> result.packing != null).toList();
    List<Result> later = cases.stream().filter(result -> result.later).toList();
    List<Result> compared = later.stream().filter(result -> result.complete != null).toList();
    List<Result> sessions = cases.stream().filter(result -> result.due != null).toList();
    // A question that should find nothing, or be refused, is judged by its outcome alone.
    List<Result> negative = cases.stream().filter(result -> !result.positive).toList();
    return new Summary(partition, category, budget, cases.size(),
      facts(cases, result -> result.score.facts(), Fact::delivered), facts(cases, result -> result.score.facts(), Fact::qualified),
      facts(packed, result -> result.packing.facts, Fact::delivered), facts(packed, result -> result.packing.facts, Fact::qualified),
      new Ratio(sum(cases, r -> r.score.disputedNoticed()), sum(cases, r -> r.score.disputed())),
      new Ratio(sum(cases, r -> r.score.affectedNoticed()), sum(cases, r -> r.score.affected())),
      new Ratio(sum(later, Result::repeatedTokens), sum(later, Result::tokens)),
      new Ratio(sum(compared, r -> r.complete.repeatedTokens), sum(compared, r -> r.complete.tokens)),
      new Ratio(sum(sessions, Result::received), sum(sessions, Result::due)),
      new Ratio((int) negative.stream().filter(r -> r.score.failures().stream().noneMatch(f -> f.startsWith("wrong_outcome"))).count(), negative.size()),
      sum(cases, r -> r.score.exposures()), sum(cases, r -> r.score.failures().size()),
      sum(cases, Result::tokens), sum(packed, r -> r.packing.tokens), sum(cases, r -> r.recallTokens == null ? 0 : r.recallTokens));
  }

  static Ratio facts(List<Result> cases, java.util.function.Function<Result, List<Fact>> facts, Predicate<Fact> hit) {
    List<Fact> all = cases.stream().flatMap(result -> facts.apply(result).stream()).toList();
    return new Ratio((int) all.stream().filter(hit).count(), all.size());
  }

  private static int sum(List<Result> cases, ToIntFunction<Result> value) {
    return cases.stream().mapToInt(value).sum();
  }
}
