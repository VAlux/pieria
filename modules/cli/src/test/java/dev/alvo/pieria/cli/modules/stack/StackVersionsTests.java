package dev.alvo.pieria.cli.modules.stack;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StackVersionsTests {

  @Test
  void comparesReleaseTagsNumerically() {
    assertThat(StackVersions.compare("v0.10.0.0", "v0.9.9.9")).isPositive();
    assertThat(StackVersions.compare("v0.2.0.2", "v0.3.0.0")).isNegative();
    assertThat(StackVersions.compare("v1.0", "v1.0")).isZero();
    assertThat(StackVersions.compare("v1.0", "v1.0.0")).isZero();
  }

  @Test
  void recognisesReleaseTags() {
    assertThat(StackVersions.isRelease("v0.2.0.2")).isTrue();
    assertThat(StackVersions.isRelease("dev")).isFalse();
    assertThat(StackVersions.isRelease("0.2.0.2")).isFalse();
    assertThat(StackVersions.isRelease("latest")).isFalse();
    assertThat(StackVersions.isRelease(null)).isFalse();
  }

  @Test
  void newerThanFindsANewerRunningRelease() {
    assertThat(StackVersions.newerThan("v0.2.0.2", List.of("v0.3.0.0", "v0.2.0.2"))).contains("v0.3.0.0");
    assertThat(StackVersions.newerThan("v0.3.0.0", List.of("v0.3.0.0", "v0.2.0.2"))).isEmpty();
  }

  @Test
  void newerThanIgnoresDevAndUnknownTags() {
    assertThat(StackVersions.newerThan("dev", List.of("v9.0.0.0"))).isEmpty();
    assertThat(StackVersions.newerThan("v0.2.0.2", List.of("dev", "latest", ""))).isEmpty();
  }
}
