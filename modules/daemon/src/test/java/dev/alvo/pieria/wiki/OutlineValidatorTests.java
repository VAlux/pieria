package dev.alvo.pieria.wiki;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.wiki.WikiData.Section;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OutlineValidatorTests {
  private static final Set<String> PAGES = Set.of("a", "b", "c", "d");

  private static void rejected(String raw) {
    assertThatThrownBy(() -> OutlineValidator.parse(raw, PAGES))
      .isInstanceOfSatisfying(WikiException.class, e -> {
        assertThat(e.status()).isEqualTo(422);
        assertThat(e.getMessage()).isEqualTo("invalid_outline");
      });
  }

  @Test void validOutlineParses() {
    List<Section> sections = OutlineValidator.parse("""
      {"sections":[{"title":"Data","subjects":["a","b"],"sections":[{"title":"Raw","subjects":["c"]}]},
      {"title":"Code","subjects":["d"]}]}""", PAGES);

    assertThat(sections).extracting(Section::title).containsExactly("Data", "Code");
    assertThat(sections.get(0).subjectIds()).containsExactly("a", "b");
    assertThat(sections.get(0).sections()).hasSize(1);
    assertThat(sections.get(0).sections().get(0).subjectIds()).containsExactly("c");
    assertThat(sections.get(1).sections()).isEmpty();
  }

  @Test void unknownAndDuplicateIdsAreDroppedFirstPlacementWins() {
    List<Section> sections = OutlineValidator.parse("""
      {"sections":[{"title":"One","subjects":["a","zz","b"]},{"title":"Two","subjects":["a","c","d"]}]}""", PAGES);

    assertThat(sections.get(0).subjectIds()).containsExactly("a", "b");
    assertThat(sections.get(1).subjectIds()).containsExactly("c", "d");
  }

  @Test void unplacedIdsGoToOtherTopics() {
    List<Section> sections = OutlineValidator.parse("""
      {"sections":[{"title":"One","subjects":["a","b","c"]}]}""", PAGES);

    assertThat(sections).extracting(Section::title).containsExactly("One", "Other topics");
    assertThat(sections.get(1).subjectIds()).containsExactly("d");
  }

  @Test void emptySectionsAreDropped() {
    List<Section> sections = OutlineValidator.parse("""
      {"sections":[{"title":"Empty","subjects":["zz"]},{"title":"One","subjects":["a","b","c","d"]}]}""", PAGES);

    assertThat(sections).extracting(Section::title).containsExactly("One");
  }

  @Test void depthBeyondTwoIsFlattenedIntoTheSecondLevel() {
    List<Section> sections = OutlineValidator.parse("""
      {"sections":[{"title":"Top","subjects":["a"],"sections":[{"title":"Mid","subjects":["b"],
      "sections":[{"title":"Deep","subjects":["c","d"]}]}]}]}""", PAGES);

    Section mid = sections.get(0).sections().get(0);
    assertThat(mid.subjectIds()).containsExactly("b", "c", "d");
    assertThat(mid.sections()).isEmpty();
  }

  @Test void lowCoverageOrInvalidJsonIsRejected() {
    rejected("""
      {"sections":[{"title":"One","subjects":["a"]}]}""");
    rejected("not json");
    rejected("{\"other\":[]}");
  }

  @Test void titlesWithNewlinesOrOver80CharsAreRejected() {
    rejected("{\"sections\":[{\"title\":\"Two\\nlines\",\"subjects\":[\"a\",\"b\",\"c\",\"d\"]}]}");
    rejected("{\"sections\":[{\"title\":\"" + "x".repeat(81) + "\",\"subjects\":[\"a\",\"b\",\"c\",\"d\"]}]}");
    rejected("{\"sections\":[{\"title\":\"\",\"subjects\":[\"a\",\"b\",\"c\",\"d\"]}]}");
  }
}
