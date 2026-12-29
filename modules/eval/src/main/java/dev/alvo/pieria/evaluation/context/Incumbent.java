package dev.alvo.pieria.evaluation.context;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.alvo.pieria.evaluation.context.ContextReport.BudgetChange;
import dev.alvo.pieria.evaluation.context.ContextReport.CaseChange;
import dev.alvo.pieria.evaluation.context.ContextReport.Comparison;
import dev.alvo.pieria.evaluation.context.ContextReport.Kind;
import dev.alvo.pieria.evaluation.context.ContextReport.Ratio;
import dev.alvo.pieria.evaluation.context.ContextReport.Result;
import dev.alvo.pieria.evaluation.context.ContextScorer.Fact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What a run is measured against: the frozen result checked in beside the corpus, or any earlier report. It holds the
 * outcome of every case rather than a rate, so a loss in one case can't hide behind a gain in another.
 */
record Incumbent(String corpusDigest, String tokenizer, Map<String, String> models, Map<String, String> settings,
                 Map<String, Frozen> cases) {
  static final Path DEFAULT_PATH = Path.of("modules/eval/src/test/resources/context/incumbent.json");
  private static final ObjectMapper JSON = new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

  /** @param facts every fact asked for, and whether it arrived qualified; {@code text} is set only from a full report */
  record Frozen(int budget, int tokens, List<String> order, Map<String, Boolean> facts, String text) {
    static Frozen of(Result result, boolean withText) {
      Map<String, Boolean> facts = new TreeMap<>();
      result.score().facts().forEach(fact -> facts.put(fact.fact(), fact.qualified()));
      return new Frozen(result.budget(), result.tokens(), result.score().order(), facts, withText ? result.text() : null);
    }
  }

  static Incumbent of(ContextReport report, boolean withText) {
    Map<String, Frozen> cases = new TreeMap<>();
    report.results().stream().filter(result -> result.kind() == Kind.BUDGET)
      .forEach(result -> cases.put(result.key(), Frozen.of(result, withText)));
    var setup = report.setup();
    return new Incumbent(setup.corpusDigest(), setup.tokenizer(), setup.models(), setup.settings(), cases);
  }

  static Incumbent read(Path file) throws IOException {
    JsonNode tree = JSON.readTree(file.toFile());
    return tree.has("schema") ? of(JSON.treeToValue(tree, ContextReport.class), true) : JSON.treeToValue(tree, Incumbent.class);
  }

  /** One case per line, so that a review shows which cases a new baseline changes. */
  void write(Path file) throws IOException {
    StringBuilder text = new StringBuilder("{\n");
    text.append("\"corpusDigest\": ").append(JSON.writeValueAsString(corpusDigest)).append(",\n");
    text.append("\"tokenizer\": ").append(JSON.writeValueAsString(tokenizer)).append(",\n");
    text.append("\"models\": ").append(JSON.writeValueAsString(models)).append(",\n");
    text.append("\"settings\": ").append(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(settings)).append(",\n");
    List<String> lines = new ArrayList<>();
    for (var entry : cases.entrySet()) {
      var frozen = entry.getValue();
      lines.add(JSON.writeValueAsString(entry.getKey()) + ": "
        + JSON.writeValueAsString(new Frozen(frozen.budget, frozen.tokens, frozen.order, frozen.facts, null)).replace(",\"text\":null", ""));
    }
    Files.writeString(file, text.append("\"cases\": {\n").append(String.join(",\n", lines)).append("\n}}\n"));
  }

  /** Compares the cases both have. Different corpora or tokenizers can't be compared at all. */
  Comparison compare(ContextReport report, String name) {
    if (!corpusDigest.equals(report.setup().corpusDigest()) || !tokenizer.equals(report.setup().tokenizer())) {
      throw new IllegalArgumentException(name + " was measured on another corpus or tokenizer. After reviewing a corpus change,"
        + " freeze a new result with --split=all --freeze");
    }
    List<Result> shared = report.results().stream().filter(result -> result.kind() == Kind.BUDGET && cases.containsKey(result.key())).toList();
    List<CaseChange> changes = new ArrayList<>();
    for (Result result : shared) {
      Frozen before = cases.get(result.key());
      Map<String, Boolean> after = Frozen.of(result, false).facts;
      List<String> lost = before.facts.entrySet().stream().filter(fact -> fact.getValue() && !after.getOrDefault(fact.getKey(), false))
        .map(Map.Entry::getKey).toList();
      List<String> gained = after.entrySet().stream().filter(fact -> fact.getValue() && !before.facts.getOrDefault(fact.getKey(), false))
        .map(Map.Entry::getKey).toList();
      boolean reordered = !before.order.equals(result.score().order());
      if (!lost.isEmpty() || !gained.isEmpty() || reordered || before.tokens != result.tokens()) {
        changes.add(new CaseChange(result.key(), lost, gained, before.tokens, result.tokens(), reordered, before.text));
      }
    }
    List<BudgetChange> budgets = new ArrayList<>();
    for (int budget : shared.stream().map(Result::budget).distinct().sorted().toList()) {
      List<Result> cases = shared.stream().filter(result -> result.budget() == budget).toList();
      List<Boolean> before = cases.stream().flatMap(result -> this.cases.get(result.key()).facts.values().stream()).toList();
      budgets.add(new BudgetChange(budget, new Ratio((int) before.stream().filter(qualified -> qualified).count(), before.size()),
        ContextReport.facts(cases, result -> result.score().facts(), Fact::qualified),
        cases.stream().mapToLong(result -> this.cases.get(result.key()).tokens).sum(), cases.stream().mapToLong(Result::tokens).sum()));
    }
    boolean noLoss = budgets.stream().noneMatch(change -> change.after().below(change.before()));
    boolean gain = budgets.stream().anyMatch(change -> change.before().below(change.after()) || change.tokensAfter() < change.tokensBefore());
    long lost = changes.stream().filter(change -> !change.lost().isEmpty()).count();
    String verdict = !report.failures().isEmpty() ? "Not promotable: the run has failures."
      : !noLoss ? "Not promotable: qualified recall fell."
      : !gain ? "No measured gain."
      : lost > 0 ? "Promotable once the " + lost + " cases that lost a fact are reviewed."
      : "Promotable: no case lost a fact.";
    return new Comparison(name, budgets, changes, noLoss, gain, verdict);
  }
}
