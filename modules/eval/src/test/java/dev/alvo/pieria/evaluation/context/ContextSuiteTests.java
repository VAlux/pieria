package dev.alvo.pieria.evaluation.context;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/** Plays the whole corpus against a real daemon and a deterministic stub provider, without the network. */
class ContextSuiteTests {
  @Test
  void theCorpusHasNoFailuresAndNoLossAgainstTheIncumbent() throws IOException {
    ContextReport report = ContextEval.run(ContextEvalConfig.parse("--split=all"));

    assertThat(report.failures()).isEmpty();
    assertThat(report.comparison().budgets()).extracting(ContextReport.BudgetChange::budget).contains(1500, 4000);
    assertThat(report.comparison().noLoss()).as("%s: %s", report.comparison().verdict(), report.comparison().cases()).isTrue();
    // Every frozen case was played, so none can be dropped to hide a loss.
    assertThat(report.results().stream().filter(result -> result.kind() == ContextReport.Kind.BUDGET).map(ContextReport.Result::key))
      .containsAll(Incumbent.read(Incumbent.DEFAULT_PATH).cases().keySet());
  }
}
