package dev.alvo.pieria.evaluation.context;

import dev.alvo.pieria.evaluation.context.ContextScorer.Seed;
import dev.alvo.pieria.evaluation.context.RenderedContext.Claim;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RenderedContextTests {
  private static final Map<String, String> HANDLES = Map.of("h1", "work", "h2", "work");

  @Test
  void readsClaimsWarningsAndFooter() {
    RenderedContext context = RenderedContext.parse("""
      Some sources could not be read.
      [own · disputed · h1] # Rule

      Say "yes" [twice].
      ! Unresolved conflict with memory_get("h2") [own]. Reported reason: "Two rules"
      [profile: child · own · h2] Second.
      3 more · memory_get("h9")""", HANDLES);

    assertThat(context.preamble()).isEqualTo("Some sources could not be read.");
    assertThat(context.claims()).extracting(Claim::handle).containsExactly("h1", "h2");
    Claim first = context.claims().getFirst();
    assertThat(first.body()).isEqualTo("# Rule\n\nSay \"yes\" [twice].");
    assertThat(first.evidence()).isEqualTo("Say \"yes\" [twice].");
    assertThat(first.disputed()).isTrue();
    assertThat(first.needsReview()).isFalse();
    assertThat(first.warnings()).hasSize(1);
    assertThat(context.claims().getLast().body()).isEqualTo("Second.");
    assertThat(context.claims().getLast().label()).isEqualTo("profile: child · own");
  }

  @Test
  void aStoredLineThatLooksLikeAClaimStaysInItsBody() {
    RenderedContext context = RenderedContext.parse("[own · h1] Quote:\n[own · h7] not a claim", HANDLES);

    assertThat(context.claims()).singleElement().extracting(Claim::body).isEqualTo("Quote:\n[own · h7] not a claim");
  }

  @Test
  void identityIgnoresHandlesButNotAChangedWarning() {
    String text = "[own · disputed · h1] Ten.\n! Unresolved conflict with memory_get(\"h2\") [own]. Reported reason: \"a\"";
    RenderedContext first = RenderedContext.parse(text, HANDLES);
    RenderedContext again = RenderedContext.parse(text.replace("h1", "h8").replace("\"h2\"", "\"h9\""), Map.of("h8", "work"));
    RenderedContext reworded = RenderedContext.parse(text.replace("\"a\"", "\"b\""), HANDLES);

    assertThat(again.identity(again.claims().getFirst())).isEqualTo(first.identity(first.claims().getFirst()));
    assertThat(reworded.identity(reworded.claims().getFirst())).isNotEqualTo(first.identity(first.claims().getFirst()));
  }

  @Test
  void theBaselinePacksWholeMemoriesInOrderAndStopsAtTheFirstThatDoesNotFit() {
    String longText = "First line.\n" + "Filler sentence without an answer. ".repeat(40).strip();
    List<Seed> seeds = List.of(new Seed("small", "work", "A short one."), new Seed("long", "work", longText), new Seed("last", "work", "Tiny."));
    RenderedContext complete = RenderedContext.parse("[own · h1] A short one.\n[own · partial · h2] First line.\n[own · h3] Tiny.",
      Map.of("h1", "work", "h2", "work", "h3", "work"));

    var tight = PrefixBaseline.pack(complete, seeds, 60);
    // "Tiny." would fit, but skipping ahead would already be a smarter packing than the baseline claims to be.
    assertThat(tight.context().claims()).extracting(Claim::body).containsExactly("A short one.");
    assertThat(tight.text()).isEqualTo("[own · h1] A short one.\n2 more");
    assertThat(Tokens.count(tight.text())).isLessThanOrEqualTo(60);

    var roomy = PrefixBaseline.pack(complete, seeds, 1500);
    assertThat(roomy.context().claims()).extracting(Claim::body).containsExactly("A short one.", longText, "Tiny.");
    assertThat(roomy.text()).doesNotContain("partial").doesNotContain("more");
  }

  @Test
  void theBaselinePaysForWarnings() {
    List<Seed> seeds = List.of(new Seed("a", "work", "Ten."));
    String text = "[own · disputed · h1] Ten.\n! Unresolved conflict with memory_get(\"h2\") [own]. Reported reason: \"a\"";

    assertThat(PrefixBaseline.pack(RenderedContext.parse(text, HANDLES), seeds, 1500).text()).isEqualTo(text);
    assertThat(PrefixBaseline.pack(RenderedContext.parse(text, HANDLES), seeds, Tokens.count(text) - 1).context().claims()).isEmpty();
  }
}
