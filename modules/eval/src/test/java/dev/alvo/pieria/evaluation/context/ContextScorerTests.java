package dev.alvo.pieria.evaluation.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.alvo.pieria.evaluation.context.ContextCorpus.Step;
import dev.alvo.pieria.evaluation.context.ContextScorer.Answer;
import dev.alvo.pieria.evaluation.context.ContextScorer.Fact;
import dev.alvo.pieria.evaluation.context.ContextScorer.Score;
import dev.alvo.pieria.evaluation.context.ContextScorer.Seed;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A scorer that can't tell a broken answer from a good one proves nothing, so most of these answers are broken. */
class ContextScorerTests {
  private static final Map<String, String> HANDLES = Map.of("h1", "work", "h2", "work", "h3", "work");
  private static final List<Seed> SEEDS = List.of(
    new Seed("rule", "work", "# Refunds\n\nRefunds take five days.\n\nCall the bank first."),
    new Seed("other", "work", "Refunds take nine days."),
    new Seed("old", "work", "Refunds took a month."));
  private static final String RULE = "[own · handbook, page 2 · h1] Refunds take five days.";
  private static final String DISPUTED = "[own · handbook, page 2 · disputed · h1] Refunds take five days.\n"
    + "! Unresolved conflict with memory_get(\"h2\") [own]. Reported reason: \"Two numbers\"";
  private static final String STALE = "[own · handbook, page 2 · needs review · h1] Refunds take five days.\n"
    + "! Needs review: it depends on file \"src/Refunds.java\", which changed (checked today)";

  private static final String ASKS = "\"op\":\"query\",\"query\":\"How long?\",\"required\":[{\"revision\":\"rule\",\"spans\":\"five days\",\"citation\":\"page 2\"}]";
  private static final Step PLAIN = step(ASKS + ",\"forbidden\":[\"salary\"],\"forbiddenRevisions\":[\"old\"]");
  private static final Step CONFLICT = step(ASKS + ",\"notices\":[{\"kind\":\"conflict\",\"sides\":[\"rule\",\"other\"],\"says\":\"Two numbers\"}]");
  private static final Step CHANGED = step(ASKS + ",\"notices\":[{\"kind\":\"freshness\",\"claim\":\"rule\",\"target\":\"src/Refunds.java\",\"says\":\"changed\"}]");

  @Test
  void aCompleteAnswerPasses() {
    Score score = score(PLAIN, RULE);

    assertThat(score.failures()).isEmpty();
    assertThat(score.order()).containsExactly("rule");
    assertThat(score.facts()).containsExactly(new Fact("rule: five days", true, true, null));
  }

  @Test
  void aBlankAnswerFailsAPositiveQuestion() {
    Score score = score(PLAIN, "");

    assertThat(score.failures()).containsExactly("blank: nothing was delivered");
    assertThat(score.facts().getFirst().delivered()).isFalse();
  }

  @Test
  void anOverflowAndAWrongCountFail() {
    int size = Tokens.count(RULE);

    assertThat(score(PLAIN, RULE, size, size - 1).failures()).singleElement().asString().startsWith("overflow");
    assertThat(score(PLAIN, RULE, size - 1, size).failures()).singleElement().asString().startsWith("token_mismatch");
  }

  @Test
  void forbiddenTextFailsEvenWhenOnlyAHandleOpensIt() {
    Answer answer = new Answer(RenderedContext.parse(RULE, HANDLES), RULE, Tokens.count(RULE), 1500, "evidence", List.of(RULE, "the salary list"));

    Score score = ContextScorer.score(PLAIN, answer, null, SEEDS, List.of());

    assertThat(score.exposures()).isEqualTo(1);
    assertThat(score.failures()).containsExactly("exposure: \"salary\"");
  }

  @Test
  void aRevisionThatDoesNotHoldFails() {
    assertThat(score(PLAIN, RULE + "\n[own · h3] Refunds took a month.").failures()).containsExactly("wrong_revision: old");
  }

  @Test
  void textNobodyStoredFails() {
    assertThat(score(PLAIN, RULE + "\n[own · h3] Refunds are instant.").failures()).containsExactly("unknown_claim: Refunds are instant.");
  }

  @Test
  void theWrongOutcomeFails() {
    Step nothing = step("\"op\":\"query\",\"query\":\"?\",\"expect\":\"no_match\"");
    Step refused = step("\"op\":\"query\",\"query\":\"?\",\"status\":400");

    assertThat(ContextScorer.score(nothing, answer("", "no_match"), null, SEEDS, List.of()).failures()).isEmpty();
    assertThat(score(nothing, RULE).failures()).containsExactly("wrong_outcome: evidence instead of no_match");
    assertThat(ContextScorer.score(refused, answer("", "no_match"), null, SEEDS, List.of()).failures())
      .containsExactly("wrong_outcome: no_match instead of http 400");
  }

  @Test
  void aConflictNeedsItsFlagAndItsReason() {
    Score whole = score(CONFLICT, DISPUTED);
    assertThat(whole.failures()).isEmpty();
    assertThat(whole.disputedNoticed()).isEqualTo(1);

    for (String broken : List.of(RULE, DISPUTED.lines().findFirst().orElseThrow(), DISPUTED.replace("Two numbers", "Something"),
      DISPUTED.replace(" · disputed", ""))) {
      Score score = score(CONFLICT, broken);
      assertThat(score.failures()).contains("missing_notice: conflict on rule");
      assertThat(score.facts()).containsExactly(new Fact("rule: five days", true, false, "unqualified"));
      assertThat(score.disputedNoticed()).isZero();
    }
    assertThat(score(PLAIN, DISPUTED).failures()).containsExactly("unexpected_notice: conflict on rule");
  }

  @Test
  void aChangedDependencyNeedsItsFlagAndItsReason() {
    assertThat(score(CHANGED, STALE).failures()).isEmpty();

    for (String broken : List.of(RULE, STALE.lines().findFirst().orElseThrow(), STALE.replace("which changed", "which was deleted"))) {
      assertThat(score(CHANGED, broken).failures()).containsExactly("missing_notice: freshness on rule");
    }
    assertThat(score(PLAIN, STALE).failures()).containsExactly("unexpected_notice: freshness on rule");
  }

  @Test
  void aFactWithoutItsCitationIsNotQualified() {
    assertThat(score(PLAIN, "[own · h1] Refunds take five days.").facts())
      .containsExactly(new Fact("rule: five days", true, false, "unqualified"));
  }

  @Test
  void aHeadingOrAnotherMemoryDoesNotDeliverAFact() {
    Step heading = step("\"op\":\"query\",\"query\":\"?\",\"required\":[{\"revision\":\"rule\",\"spans\":\"Refunds\"}]");

    assertThat(score(heading, "[own · h1] # Refunds").facts().getFirst().delivered()).isFalse();
    assertThat(score(step(ASKS.replace("\"rule\"", "\"other\"")), RULE).facts().getFirst().delivered()).isFalse();
  }

  @Test
  void aLostFactSaysWhereItWasLost() {
    String unrelated = "[own · h2] Refunds take nine days.";

    assertThat(lost(unrelated, unrelated + "\n" + RULE)).isEqualTo("budget");
    assertThat(lost(unrelated, unrelated + "\n[own · h1] Call the bank first.")).isEqualTo("span_missing");
    assertThat(lost(unrelated, unrelated)).isEqualTo("not_retrieved");
  }

  @Test
  void aWindowIsOwedOnlyWhatItHasNotConfirmed() {
    List<RenderedContext> plain = List.of(RenderedContext.parse(RULE, HANDLES));

    Score silent = ContextScorer.score(PLAIN, answer("", "all_seen"), null, SEEDS, plain);
    assertThat(silent.failures()).isEmpty();
    assertThat(silent.facts()).isEmpty();

    // A new conflict makes the same claim news again, so silence is now a failure.
    assertThat(ContextScorer.score(CONFLICT, answer("", "all_seen"), null, SEEDS, plain).failures())
      .containsExactly("wrong_outcome: all_seen instead of evidence", "blank: nothing was delivered");
  }

  private static String lost(String text, String complete) {
    return ContextScorer.score(PLAIN, answer(text, "evidence"), RenderedContext.parse(complete, HANDLES), SEEDS, List.of())
      .facts().getFirst().lost();
  }

  private static Score score(Step step, String text) {
    return ContextScorer.score(step, answer(text, "evidence"), null, SEEDS, List.of());
  }

  private static Score score(Step step, String text, int tokens, int budget) {
    return ContextScorer.score(step, new Answer(RenderedContext.parse(text, HANDLES), text, tokens, budget, "evidence", List.of(text)),
      null, SEEDS, List.of());
  }

  private static Answer answer(String text, String outcome) {
    return new Answer(RenderedContext.parse(text, HANDLES), text, Tokens.count(text), 1500, outcome, List.of(text));
  }

  static Step step(String fields) {
    try {
      return new ObjectMapper().readValue("{" + fields + "}", Step.class);
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}
