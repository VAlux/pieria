package dev.alvo.pieria.domain.memory;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SourceFilterTests {

  @Test
  void noneAdmitsEverything() {
    assertThat(SourceFilter.NONE.admits(null)).isTrue();
    assertThat(SourceFilter.NONE.admits("a")).isTrue();
    assertThat(SourceFilter.NONE.isEmpty()).isTrue();
  }

  @Test
  void includeLimitsToNamedSources() {
    SourceFilter filter = SourceFilter.of(List.of("a"), List.of());

    assertThat(filter.admits("a")).isTrue();
    assertThat(filter.admits("b")).isFalse();
    assertThat(filter.admits(null)).isFalse();
  }

  @Test
  void excludeKeepsOwnMemories() {
    SourceFilter filter = SourceFilter.of(List.of(), List.of("a"));

    assertThat(filter.admits("a")).isFalse();
    assertThat(filter.admits(null)).isTrue();
  }

  @Test
  void excludeWinsOverInclude() {
    assertThat(SourceFilter.of(List.of("a"), List.of("a")).admits("a")).isFalse();
  }

  @Test
  void nullListsAreEmpty() {
    assertThat(SourceFilter.of(null, null).isEmpty()).isTrue();
  }

  @Test
  void aMemoryWithNoDerivationIsJudgedByItsOrigin() {
    SourceFilter filter = SourceFilter.of(List.of("a"), List.of());

    assertThat(filter.admits("a", null)).isTrue();
    assertThat(filter.admits(null, null)).isFalse();
  }

  @Test
  void ownOnlyRejectsADerivedMemoryWithAnySource() {
    assertThat(SourceFilter.OWN_ONLY.admits(null, new Derivation(Set.of("a"), true))).isFalse();
    assertThat(SourceFilter.OWN_ONLY.admits(null, new Derivation(Set.of("a"), false))).isFalse();
    assertThat(SourceFilter.OWN_ONLY.admits(null, new Derivation(Set.of(), true))).isTrue();
  }

  @Test
  void excludeRejectsADerivedMemoryRestingOnAnExcludedSource() {
    SourceFilter filter = SourceFilter.of(List.of(), List.of("a"));

    assertThat(filter.admits(null, new Derivation(Set.of("a", "b"), true))).isFalse();
    assertThat(filter.admits(null, new Derivation(Set.of("b"), true))).isTrue();
    assertThat(filter.admits(null, new Derivation(Set.of(), true))).isTrue();
  }

  @Test
  void includeAdmitsADerivedMemoryOnlyWhenEverySourceIsIncludedAndNoOwnInput() {
    SourceFilter filter = SourceFilter.of(List.of("a"), List.of());

    assertThat(filter.admits(null, new Derivation(Set.of("a"), false))).isTrue();
    assertThat(filter.admits(null, new Derivation(Set.of("a"), true))).isFalse();
    assertThat(filter.admits(null, new Derivation(Set.of("a", "b"), false))).isFalse();
    assertThat(filter.admits(null, new Derivation(Set.of(), true))).isFalse();
  }

  @Test
  void ownAndAdmitsOwnMemoriesTheListedSourcesAndDerivedMemoriesWithinThem() {
    SourceFilter filter = SourceFilter.ownAnd(Set.of("a"));

    assertThat(filter.isEmpty()).isFalse();
    assertThat(filter.admits(null, null)).isTrue();
    assertThat(filter.admits("a", null)).isTrue();
    assertThat(filter.admits("b", null)).isFalse();
    assertThat(filter.admits(null, new Derivation(Set.of("a"), true))).isTrue();
    assertThat(filter.admits(null, new Derivation(Set.of(), true))).isTrue();
    assertThat(filter.admits(null, new Derivation(Set.of("b"), true))).isFalse();
  }

  @Test
  void ownAndWithNoSourcesAdmitsOnlyOwnMemories() {
    SourceFilter filter = SourceFilter.ownAnd(Set.of());

    assertThat(filter.isEmpty()).isFalse();
    assertThat(filter.admits(null)).isTrue();
    assertThat(filter.admits("a")).isFalse();
    assertThat(filter.admits(null, new Derivation(Set.of(), true))).isTrue();
    assertThat(filter.admits(null, new Derivation(Set.of("a"), false))).isFalse();
  }

  @Test
  void ownAndStillLetsExcludeWin() {
    SourceFilter filter = new SourceFilter(Set.of("a"), Set.of("a"), false, true);

    assertThat(filter.admits("a")).isFalse();
    assertThat(filter.admits(null, new Derivation(Set.of("a"), true))).isFalse();
  }

  @Test
  void rejectsUnsafeIds() {
    assertThatThrownBy(() -> SourceFilter.of(List.of("a' OR 1=1"), List.of()))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SourceFilter.of(List.of(), List.of("a' OR 1=1")))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SourceFilter.ownAnd(Set.of("a' OR 1=1")))
      .isInstanceOf(IllegalArgumentException.class);
  }
}
