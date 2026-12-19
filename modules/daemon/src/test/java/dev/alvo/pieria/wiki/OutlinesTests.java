package dev.alvo.pieria.wiki;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.Section;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OutlinesTests {
  static Subject page(String id, Kind kind, String entityType) {
    return new Subject(id, kind, id, List.of(), entityType, List.of(), List.of(), List.of(), Set.of(id), 5, 1.0, 1, 0.0,
      State.PAGE, null, "sig-" + id);
  }

  @Test void driftIsOneMinusJaccard() {
    assertThat(Outlines.drift(Set.of("a", "b"), Set.of("b", "c"))).isEqualTo(2.0 / 3, org.assertj.core.data.Offset.offset(1e-9));
    assertThat(Outlines.drift(Set.of("a"), Set.of("a"))).isZero();
    assertThat(Outlines.drift(Set.of(), Set.of())).isZero();
    assertThat(Outlines.drift(Set.of("a"), Set.of("b"))).isEqualTo(1.0);
  }

  @Test void reconcilePrunesAndPlacesBesideTheFirstRelatedPage() {
    var sections = List.of(
      new Section("One", List.of("a", "b"), List.of()),
      new Section("Two", List.of("c"), List.of(new Section("Nested", List.of("d"), List.of()))));
    var pages = List.of(page("a", Kind.ENTITY, "tool"), page("b", Kind.ENTITY, "tool"),
      page("d", Kind.ENTITY, "tool"), page("e", Kind.ENTITY, "tool"));

    var result = Outlines.reconcile(sections, pages, Map.of("e", List.of("gone", "b")));

    assertThat(result).extracting(Section::title).containsExactly("One", "Two");
    assertThat(result.get(0).subjectIds()).containsExactly("a", "b", "e");
    assertThat(result.get(1).subjectIds()).isEmpty();
    assertThat(result.get(1).sections().get(0).subjectIds()).containsExactly("d");
  }

  @Test void reconcileRemovesEmptiedSectionsAndCollectsStrangersUnderOtherTopics() {
    var sections = List.of(new Section("One", List.of("c"), List.of()), new Section("Two", List.of("a"), List.of()));
    var pages = List.of(page("a", Kind.ENTITY, "tool"), page("n", Kind.ENTITY, "tool"));

    var result = Outlines.reconcile(sections, pages, Map.of());

    assertThat(result).extracting(Section::title).containsExactly("Two", "Other topics");
    assertThat(result.get(1).subjectIds()).containsExactly("n");
  }

  @Test void fallbackGroupsByEntityTypeInFixedOrder() {
    var pages = List.of(
      page("o", Kind.ENTITY, "place"), page("code", Kind.CODE, null), page("cl", Kind.CLUSTER, null),
      page("pe", Kind.ENTITY, "person"), page("to", Kind.ENTITY, "tool"), page("co", Kind.ENTITY, "concept"),
      page("pr", Kind.ENTITY, "project"), page("pr2", Kind.ENTITY, "project"));

    var sections = OutlineFallback.byKind(pages);

    assertThat(sections).extracting(Section::title)
      .containsExactly("Projects", "Concepts", "Tools", "People", "Topics", "Code", "Other");
    assertThat(sections.get(0).subjectIds()).containsExactly("pr", "pr2");
    assertThat(OutlineFallback.byKind(List.of(page("to", Kind.ENTITY, "tool"))))
      .extracting(Section::title).containsExactly("Tools");
  }
}
