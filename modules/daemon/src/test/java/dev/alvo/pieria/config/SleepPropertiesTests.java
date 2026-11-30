package dev.alvo.pieria.config;

import dev.alvo.pieria.config.model.DaemonOverrides;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SleepPropertiesTests {

  @Test
  void defaultsMatchTheSpec() {
    var d = SleepProperties.DEFAULT;
    assertThat(List.of(d.auto(), d.budget(), d.minIntervalHours(), d.minNewMemories(), d.clusters(), d.idleMinutes()))
      .containsExactly(true, 500, 20, 25, true, 15);
    assertThat(d.pollMs()).isEqualTo(300_000L);
    assertThat(d.chunkSize()).isEqualTo(64);
    assertThat(d.clusterFollowMinutes()).isEqualTo(30);
  }

  @Test
  void overlayInheritsNullsAndRoundTrips() {
    var o = new DaemonOverrides.Sleep(false, 200, null, null, null);
    var e = SleepProperties.DEFAULT.overlay(o);
    assertThat(e.auto()).isFalse();
    assertThat(e.budget()).isEqualTo(200);
    assertThat(e.minIntervalHours()).isEqualTo(20);
    assertThat(e.overrides()).isEqualTo(new DaemonOverrides.Sleep(false, 200, 20, 25, true));
  }

  @Test
  void overlayWithNothingIsTheSameInstance() {
    assertThat(SleepProperties.DEFAULT.overlay(null)).isSameAs(SleepProperties.DEFAULT);
  }

  @Test
  void clampsNonsenseToSafeMinimums() {
    var p = new SleepProperties(true, 0, -1, -1, true, -1, 1000, 0, 0, 0, 0, -1);
    assertThat(List.of(p.budget(), p.graphBatchSize(), p.graphBatchCharBudget(), p.scanPageSize(), p.parallelism()))
      .containsOnly(1);
    assertThat(List.of(p.minIntervalHours(), p.minNewMemories(), p.idleMinutes(), p.clusterFollowMinutes()))
      .containsOnly(0);
  }
}
