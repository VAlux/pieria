package dev.alvo.pieria.wiki;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.wiki.WikiData.ArticleInput;
import dev.alvo.pieria.wiki.WikiData.EvidenceItem;
import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.LinkTarget;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ArticleValidatorTests {
  private static final Subject SUBJECT = new Subject("s1", Kind.ENTITY, "Subject", List.of(), "tool", List.of(),
    List.of(), List.of(), Set.of(), 3, 1.0, State.PAGE, null, "sig");
  private static final ArticleInput INPUT = new ArticleInput(SUBJECT, List.of(
    new EvidenceItem("E1", "m1", "See https://example.com/docs for details", "fact", "direct", List.of()),
    new EvidenceItem("E2", "m2", "Second fact with https://other.org/x", "fact", "direct", List.of()),
    new EvidenceItem("E3", "m3", "Third", "fact", "direct", List.of())),
    List.of(), List.of(), List.of(new LinkTarget("s2", "Training")), List.of(), 3000);

  private static String clean(String raw) { return ArticleValidator.clean(raw, INPUT); }

  @Test void technicalTextSurvivesUnchanged() {
    String md = "Uses `List<String>` and a -> b.[^E1]\n\n```sh\ncmd > out.txt <tag>\n```\n\nRun `x > y`.[^E2]";
    assertThat(clean(md)).isEqualTo(md);
  }

  @Test void listsAndTablesAreAllowed() {
    String list = "- one[^E1]\n- two[^E2]";
    assertThat(clean(list)).isEqualTo(list);
    String table = "| a | b |\n|---|---|\n| x | y [^E1] |";
    assertThat(clean(table)).isEqualTo(table);
  }

  @Test void unknownCitationsAreRemoved() {
    assertThat(clean("x.[^E1][^E9]")).isEqualTo("x.[^E1]");
  }

  @Test void knownLinksBecomeWikiLinksUnknownBecomeText() {
    assertThat(clean("[[s2]] and [[zz|Foo]] too.[^E1]")).isEqualTo("[Training](wiki:s2) and Foo too.[^E1]");
  }

  @Test void externalLinksSurviveOnlyIfInCitedEvidence() {
    String out = clean("[docs](https://example.com/docs) and [x](https://evil.com/p).[^E1]");
    assertThat(out).isEqualTo("[docs](https://example.com/docs) and x.[^E1]");
    // E2 holds the URL but is never cited.
    assertThat(clean("[o](https://other.org/x).[^E1]")).isEqualTo("o.[^E1]");
  }

  @Test void imagesAndFootnoteDefinitionsAreStripped() {
    String out = clean("Text ![a](b) here.[^E1]\n\n[^E1]: some text\n\nMore.[^E2]");
    assertThat(out).doesNotContain("![").doesNotContain("[^E1]:");
    assertThat(out).contains("Text  here.[^E1]").contains("More.[^E2]");
  }

  @Test void wholeOutputFenceIsUnwrapped() {
    assertThat(clean("```markdown\nHello.[^E1]\n\nWorld.[^E2]\n```")).isEqualTo("Hello.[^E1]\n\nWorld.[^E2]");
  }

  @Test void rejectsBlankUncitedOrMostlyUncitedOutput() {
    assertInvalid("");
    assertInvalid("Prose without refs.");
    assertInvalid("One.[^E1]\n\nTwo.\n\nThree.");
    String five = "One.[^E1]\n\nTwo.[^E1]\n\nThree.[^E2]\n\nFour.\n\nFive.";
    assertThat(clean(five)).isEqualTo(five);
  }

  private static void assertInvalid(String raw) {
    assertThatThrownBy(() -> clean(raw)).isInstanceOfSatisfying(WikiException.class, e -> {
      assertThat(e.status()).isEqualTo(422);
      assertThat(e.getMessage()).isEqualTo("invalid_article");
    });
  }

  @Test void autolinksSurviveOnlyIfInCitedEvidence() {
    assertThat(clean("See <https://example.com/docs> and <https://evil.com/x> now.[^E1]"))
      .isEqualTo("See <https://example.com/docs> and  now.[^E1]");
  }

  @Test void linkReferenceDefinitionsAreStrippedAndReferenceLinksBecomeText() {
    String out = clean("A [site][1] and [other][] here.[^E1]\n\n[1]: https://evil.com\n[other]: https://example.com/docs \"T\"");
    assertThat(out).isEqualTo("A site and other here.[^E1]");
  }

  @Test void referenceImagesAreStripped() {
    assertThat(clean("Pic ![alt][1] here.[^E1]\n\n[1]: https://evil.com/i.png")).isEqualTo("Pic  here.[^E1]");
  }

  @Test void bareUrlsSurviveOnlyIfInCitedEvidence() {
    assertThat(clean("Docs at https://example.com/docs. Bad https://evil.com/x, ok.[^E1]"))
      .isEqualTo("Docs at https://example.com/docs. Bad , ok.[^E1]");
    assertThat(clean("Uncited https://other.org/x here.[^E1]")).isEqualTo("Uncited  here.[^E1]");
    String code = "Run `curl https://evil.com` now.[^E1]";
    assertThat(clean(code)).isEqualTo(code);
  }

  @Test void bareUrlsInParenthesesOrEmphasisAreChecked() {
    assertThat(clean("Bad (https://evil.com) here.[^E1]")).isEqualTo("Bad () here.[^E1]");
    assertThat(clean("Bad _https://evil.com_ here.[^E1]")).isEqualTo("Bad __ here.[^E1]");
    assertThat(clean("Ok (https://example.com/docs) here.[^E1]")).isEqualTo("Ok (https://example.com/docs) here.[^E1]");
    assertThat(clean("Ok [t](https://example.com/docs) here.[^E1]")).isEqualTo("Ok [t](https://example.com/docs) here.[^E1]");
  }

  @Test void malformedLinkShapesDoNotShelterUrls() {
    assertThat(clean("x](https://evil.com here.[^E1]")).isEqualTo("x]( here.[^E1]");
    assertThat(clean("[t](https://evil.com/a b) here.[^E1]")).isEqualTo("[t]( b) here.[^E1]");
    assertThat(clean("<https://evil.com here.[^E1]")).isEqualTo("< here.[^E1]");
    assertThat(clean("[t](https://example.com/docs) and [u](https://example.com/docs).[^E1]"))
      .isEqualTo("[t](https://example.com/docs) and [u](https://example.com/docs).[^E1]");
  }
}
