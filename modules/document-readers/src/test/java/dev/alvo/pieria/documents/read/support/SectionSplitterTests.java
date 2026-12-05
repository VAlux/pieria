package dev.alvo.pieria.documents.read.support;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.documents.read.support.SectionSplitter.Section;
import org.junit.jupiter.api.Test;

class SectionSplitterTests {

  @Test
  void splitsAtHeadingsKeepingPreamble() {
    assertThat(SectionSplitter.byHeadings("intro\n# A\none\n## B\ntwo"))
        .containsExactly(
            new Section(null, "intro\n"), new Section("A", "# A\none\n"), new Section("B", "## B\ntwo"));
  }

  @Test
  void textWithoutHeadingsIsOneSection() {
    assertThat(SectionSplitter.byHeadings("just text")).containsExactly(new Section(null, "just text"));
  }

  @Test
  void packNeverExceedsMax() {
    assertThat(SectionSplitter.pack("x".repeat(20_000), 7_000))
        .allMatch(p -> p.length() <= 7_000)
        .hasSize(3);
  }

  @Test
  void packPrefersLineBoundariesOverHardCuts() {
    String text = ("line of text\n").repeat(10);
    assertThat(SectionSplitter.pack(text, 40)).allMatch(p -> p.endsWith("\n") && p.length() <= 40);
  }
}
