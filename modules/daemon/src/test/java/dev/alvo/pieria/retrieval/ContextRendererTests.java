package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.api.response.RecallResponse.TemporalContext;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.retrieval.ContextHandles.Reference;
import dev.alvo.pieria.retrieval.ContextHandles.Scope;
import dev.alvo.pieria.retrieval.ContextRenderer.Unit;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContextRendererTests {
  private final TemporalSnapshot snapshot = new TemporalSnapshot(Instant.EPOCH, Instant.EPOCH, 1, false);
  private final TemporalContext temporal = new TemporalContext(Instant.EPOCH, Instant.EPOCH, 1, List.of());
  private final ContextHandles handles = new ContextHandles(Clock.systemUTC());
  private final ContextRenderer renderer = new ContextRenderer(handles);

  private ContextResponse pack(List<Unit> units, TemporalContext temporal, int budget) {
    return renderer.pack(units, temporal, budget).response();
  }

  private Unit unit(String id, String text) {
    var scope = new Scope("root", "root", "work", false, snapshot, SourceFilter.NONE);
    return new Unit(new Reference(scope, id, List.of(id), 0), text, "own", null, "fts", false);
  }

  @Test
  void ordinaryTextMatchesTiktoken090O200kBaseFixtures() {
    assertThat(ContextUnits.count("A decision with evidence.")).isEqualTo(5);
    assertThat(ContextUnits.count("Пам’ять зберігає рішення.")).isEqualTo(11);
    assertThat(ContextUnits.count("👩🏽‍💻 🚀 🇺🇦")).isEqualTo(13);
    assertThat(ContextUnits.count("https://example.com/" + "a-b_c/42/".repeat(35) + "?x=1&y=2")).isEqualTo(187);
    assertThat(ContextUnits.count("# Title\n\n| A | B |\n|---|---|\n| **x** | 2 |\n\n```java\nint n = 42;\n```")).isEqualTo(31);
    assertThat(ContextUnits.count("<|endoftext|>")).isEqualTo(7);
    var units = List.of(unit("a", "Пам’ять 👋"));
    assertThat(pack(units, temporal, 21).tokens()).isEqualTo(21);
    assertThat(pack(units, temporal, 20).pieces()).isEmpty();
  }

  @Test
  void keepsMarkdownStructuresAndExceptionsTogether() {
    String longIntro = "word ".repeat(200);
    String block = "```java\n# fake heading\n\n42\n```";
    var parts = ContextUnits.split(longIntro + "\n\n# Rule\nDo this.\n\nUnless the API fails.\n\n"
      + block + "\n\n|x|y|\n|---|---|\n|1|2|");
    assertThat(parts).containsExactly(longIntro.strip(), "# Rule\nDo this.\n\nUnless the API fails.",
      "# Rule\n" + block, "# Rule\n|x|y|\n|---|---|\n|1|2|");
    assertThat(ContextUnits.split("Short\n\ntext")).hasSize(1);
  }

  @Test
  void skipsOversizeAndDeduplicatesOnlyWithMatchingProvenance() {
    var units = List.of(unit("long", "large ".repeat(5000)), unit("b", "two words"),
      unit("b", "two  words"), unit("c", "two words"));
    for (int budget : List.of(1500, 4000)) {
      var answer = pack(units, temporal, budget);
      assertThat(answer.tokens()).isEqualTo(ContextUnits.count(answer.text())).isLessThanOrEqualTo(budget);
      assertThat(answer.pieces()).hasSize(2);
      assertThat(answer.omissions()).extracting("reason").containsExactly("budget", "duplicate");
      assertThat(answer.text()).contains("2 more", "memory_get").doesNotContain("large");
    }
  }

  @Test
  void anIndivisibleUnitAboveTheCapPointsToTheOriginal() {
    var huge = unit("long", "evidence ".repeat(18000));
    assertThatThrownBy(() -> renderer.expand(handles.generate(), huge, List.of(), temporal, 16384))
      .isInstanceOfSatisfying(ContextException.class, ex -> {
        assertThat(ex.minimumBudget()).isGreaterThan(16384);
        assertThat(ex.original()).isEqualTo("/v1/profiles/work/memories/long");
      });
  }

  @Test
  void capsOmissionsAndDoesNotDropRequiredNotices() {
    var units = IntStream.range(0, 60).mapToObj(i -> unit("m" + i, "long ".repeat(200))).toList();
    var answer = pack(units, temporal, 100);
    assertThat(answer.omissions()).hasSize(50);
    assertThat(answer.omissionsTruncated()).isTrue();
    assertThat(answer.text()).startsWith("60 more");
    var historical = new TemporalContext(Instant.EPOCH, Instant.EPOCH, 1, List.of("No code coverage."));
    assertThatThrownBy(() -> pack(units, historical, 1)).isInstanceOfSatisfying(ContextException.class,
      ex -> assertThat(ex.minimumBudget()).isEqualTo(ContextUnits.count("No code coverage.\n60 more")));
    assertThat(pack(List.of(), historical, 1).tokens()).isZero();
  }
}
