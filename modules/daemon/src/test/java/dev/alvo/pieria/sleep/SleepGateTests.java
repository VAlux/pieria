package dev.alvo.pieria.sleep;

import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.sleep.SleepGate.Due;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static java.time.temporal.ChronoUnit.HOURS;
import static java.time.temporal.ChronoUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;

class SleepGateTests {
  private static final Instant NOW = Instant.parse("2026-11-30T12:00:00Z");
  /** auto on, 20 h between sleeps, 25 new memories needed, idle 15 minutes. */
  private static final SleepProperties ON = SleepProperties.DEFAULT;

  private static Due gate(SleepProperties settings, Instant lastCompleted, long counted, boolean running) {
    return SleepGate.due(settings, NOW, lastCompleted, counted, running);
  }

  private static SleepProperties withAuto(boolean auto) {
    return new SleepProperties(auto, 500, 20, 25, true, 15, 300_000L, 8, 6000, 500, 8, 30);
  }

  @Test
  void dueWhenIntervalPassedAndEnoughNew() {
    assertThat(gate(ON, NOW.minus(21, HOURS), 25, false)).isEqualTo(new Due(true, null));
  }

  @Test
  void reasonsInPrecedence() {
    assertThat(gate(withAuto(false), NOW.minus(1, HOURS), 0, true)).isEqualTo(new Due(false, "auto-off"));
    assertThat(gate(ON, NOW.minus(1, HOURS), 0, true)).isEqualTo(new Due(false, "running"));
    assertThat(gate(ON, NOW.minus(19, HOURS), 0, false)).isEqualTo(new Due(false, "not-due-interval"));
    assertThat(gate(ON, NOW.minus(21, HOURS), 24, false)).isEqualTo(new Due(false, "below-min-new"));
  }

  @Test
  void theIntervalEndsExactlyAtTheConfiguredHours() {
    assertThat(gate(ON, NOW.minus(20, HOURS), 25, false).due()).isTrue();
    assertThat(gate(ON, NOW.minus(20, HOURS).plusSeconds(1), 25, false).reason()).isEqualTo("not-due-interval");
  }

  @Test
  void neverSleptProfileIsDueOnVolumeAlone() {
    assertThat(gate(ON, null, 25, false)).isEqualTo(new Due(true, null));
    assertThat(gate(ON, null, 24, false)).isEqualTo(new Due(false, "below-min-new"));
  }

  @Test
  void idleNeedsQuietMinutesAndNoOtherWork() {
    assertThat(SleepGate.idle(NOW, NOW.minus(14, MINUTES), 15, false)).isFalse();
    assertThat(SleepGate.idle(NOW, NOW.minus(15, MINUTES), 15, false)).isTrue();
    assertThat(SleepGate.idle(NOW, NOW.minus(15, MINUTES), 15, true)).isFalse();
  }
}
