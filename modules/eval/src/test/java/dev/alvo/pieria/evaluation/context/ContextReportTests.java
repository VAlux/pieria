package dev.alvo.pieria.evaluation.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.alvo.pieria.evaluation.context.ContextReport.Kind;
import dev.alvo.pieria.evaluation.context.ContextReport.Packing;
import dev.alvo.pieria.evaluation.context.ContextReport.Ratio;
import dev.alvo.pieria.evaluation.context.ContextReport.Result;
import dev.alvo.pieria.evaluation.context.ContextReport.Setup;
import dev.alvo.pieria.evaluation.context.ContextScorer.Fact;
import dev.alvo.pieria.evaluation.context.ContextScorer.Score;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContextReportTests {
  @TempDir Path directory;

  @Test
  void ratesKeepTheirCountsAndAnEmptyOneIsNotZero() {
    assertThat(new Ratio(1, 3)).hasToString("33.3% (1/3)");
    assertThat(new Ratio(0, 0)).hasToString("n/a");
    assertThat(new Ratio(0, 0).rate()).isNull();
  }

  @Test
  void onlyBudgetCasesCount() {
    var summary = ContextReport.summarize(List.of(result("a", Kind.BUDGET, 100, true), result("b", Kind.BUDGET, 50, false),
      result("a", Kind.BELOW_EXACT, 99, false))).getFirst();

    assertThat(summary.cases()).isEqualTo(2);
    assertThat(summary.qualifiedRecall()).isEqualTo(new Ratio(1, 2));
    assertThat(summary.conflictCoverage().rate()).isNull();
    assertThat(summary.tokens()).isEqualTo(150);
  }

  @Test
  void aLossInOneCaseIsNamedEvenWhenAnotherCaseGains() throws IOException {
    var comparison = compare(report("c", result("a", Kind.BUDGET, 100, true), result("b", Kind.BUDGET, 100, false)),
      report("c", result("a", Kind.BUDGET, 90, false), result("b", Kind.BUDGET, 100, true)));

    assertThat(comparison.noLoss()).isTrue();
    assertThat(comparison.cases()).filteredOn(change -> !change.lost().isEmpty()).singleElement()
      .satisfies(change -> assertThat(change.key()).isEqualTo("a#1@1500"));
    assertThat(comparison.verdict()).startsWith("Promotable once the 1 cases");
  }

  @Test
  void promotionNeedsAGainAndNoLoss() throws IOException {
    ContextReport before = report("c", result("a", Kind.BUDGET, 100, true));

    assertThat(compare(before, before).verdict()).isEqualTo("No measured gain.");
    assertThat(compare(before, report("c", result("a", Kind.BUDGET, 80, true))).verdict()).isEqualTo("Promotable: no case lost a fact.");
    assertThat(compare(before, report("c", result("a", Kind.BUDGET, 10, false))).verdict()).isEqualTo("Not promotable: qualified recall fell.");
    assertThat(compare(before, report("c", result("a", Kind.BUDGET, 80, true, "overflow: 9"))).verdict()).startsWith("Not promotable: the run has failures");
  }

  @Test
  void anotherCorpusCannotBeCompared() {
    assertThatThrownBy(() -> compare(report("old"), report("new"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--freeze");
  }

  @Test
  void anEarlierReportCanBeTheBaselineAndBringsItsText() throws IOException {
    ContextReport before = report("c", result("a", Kind.BUDGET, 100, true));
    Path file = directory.resolve("report.json");
    new ObjectMapper().writeValue(file.toFile(), before);

    var comparison = Incumbent.read(file).compare(report("c", result("a", Kind.BUDGET, 10, false)), "report.json");

    assertThat(comparison.cases().getFirst().textBefore()).isEqualTo("text of <a>");
  }

  @Test
  void thePageShowsLossesReasonsAndSetupAndEscapesTheText() throws IOException {
    ContextReport report = report("0123456789abcdef", result("a", Kind.BUDGET, 100, false, "blank: nothing"));
    ContextReport before = report("0123456789abcdef", result("a", Kind.BUDGET, 120, true));
    String page = ContextHtml.render(new ContextReport(report.schema(), report.generatedAt(), report.setup(), report.summaries(),
      report.results(), report.latencies(), Incumbent.of(before, true).compare(report, "before.json")));

    assertThat(page).contains("0123456789ab", "commit-1", "not_retrieved", "blank: nothing", "text of &lt;a&gt;", "Not promotable")
      .doesNotContain("text of <a>").doesNotContain("src=\"http").doesNotContain("<link");
  }

  @Test
  void latencyPercentilesLeaveTimeoutsOut() {
    var latency = ContextEval.latency("warm", Arrays.asList(3.0, 1.0, null, 2.0));

    assertThat(latency.requests()).isEqualTo(4);
    assertThat(latency.timeouts()).isEqualTo(1);
    assertThat(latency.p50Millis()).isEqualTo(2.0);
    assertThat(latency.p95Millis()).isEqualTo(3.0);
    assertThat(ContextEval.latency("warm", Arrays.asList((Double) null)).p50Millis()).isNull();
  }

  @Test
  void flagsAreCheckedBeforeAnythingRuns() {
    var config = ContextEvalConfig.parse("--split=held-out", "--budgets=4000,1500,1500");
    assertThat(config.split()).isEqualTo("held-out");
    assertThat(config.budgets()).containsExactly(1500, 4000);
    assertThat(ContextEvalConfig.parse().split()).isEqualTo("dev");

    for (String[] wrong : List.of(new String[] {"--split=test"}, new String[] {"--budgets=0"}, new String[] {"--budgets=16385"},
      new String[] {"--bugdets=1"}, new String[] {"--freeze"}, new String[] {"--split=all", "--freeze", "--models=m.json"})) {
      assertThatThrownBy(() -> ContextEvalConfig.parse(wrong)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  private ContextReport.Comparison compare(ContextReport before, ContextReport after) throws IOException {
    Path file = directory.resolve("incumbent.json");
    Incumbent.of(before, false).write(file);
    return Incumbent.read(file).compare(after, "incumbent.json");
  }

  private static ContextReport report(String digest, Result... results) {
    return new ContextReport(ContextReport.SCHEMA, "2026-01-01T00:00:00Z", new Setup("commit-1", 1, digest, "all", List.of(1500), Tokens.TOKENIZER,
      true, Map.of("embedding", "stub"), Map.of("k", "v"), "machine"), ContextReport.summarize(List.of(results)), List.of(results), List.of(), null);
  }

  private static Result result(String scenario, Kind kind, int tokens, boolean qualified, String... failures) {
    List<Fact> facts = List.of(new Fact("fact", qualified, qualified, qualified ? null : "not_retrieved"));
    return new Result(scenario, "c", "dev", 1, "How?", kind, 1500, "evidence", true, tokens,
      new Score(facts, 0, 0, 0, 0, 0, List.of("m"), List.of(failures)), null, null, false, 0, null, new Packing(tokens, facts, "packed"),
      200, 1.0, "text of <" + scenario + ">");
  }
}
