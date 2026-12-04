package dev.alvo.pieria.config;

import dev.alvo.pieria.config.model.DaemonOverrides;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ImportancePropertiesTests {

  @Test
  void defaultsMatchTheSpec() {
    var d = ImportanceProperties.DEFAULT;
    assertThat(List.of(d.deadlineDays(), d.scheduledDays(), d.overdueDays(), d.batchSize(), d.maxAttempts()))
      .containsExactly(3, 2, 7, 20, 3);
    assertThat(d.priorities()).isEmpty();
    assertThat(d.zone()).isEmpty();
    assertThat(d.pollMs()).isEqualTo(5000L);
    assertThat(d.schedulerEnabled()).isTrue();
    assertThat(d.zoneId()).isEqualTo(ZoneId.systemDefault());
  }

  @Test
  void overlayInheritsNullsAndRoundTrips() {
    var e = ImportanceProperties.DEFAULT.overlay(
      new DaemonOverrides.Importance("Family first", 5, null, null, "Europe/Kyiv"));
    assertThat(e.priorities()).isEqualTo("Family first");
    assertThat(e.deadlineDays()).isEqualTo(5);
    assertThat(e.scheduledDays()).isEqualTo(2);
    assertThat(e.zoneId()).isEqualTo(ZoneId.of("Europe/Kyiv"));
    assertThat(e.overrides()).isEqualTo(new DaemonOverrides.Importance("Family first", 5, 2, 7, "Europe/Kyiv"));
  }

  @Test
  void overlayWithNothingIsTheSameInstance() {
    assertThat(ImportanceProperties.DEFAULT.overlay(null)).isSameAs(ImportanceProperties.DEFAULT);
  }

  @Test
  void overlayKeepsTheProcessGlobalWorkerSettings() {
    var global = new ImportanceProperties("", 3, 2, 7, "", 50, 9, 1234L, false);

    var e = global.overlay(new DaemonOverrides.Importance("x", 1, 1, 1, null));

    assertThat(List.of(e.batchSize(), e.maxAttempts())).containsExactly(50, 9);
    assertThat(e.pollMs()).isEqualTo(1234L);
    assertThat(e.schedulerEnabled()).isFalse();
  }

  @Test
  void overlayRejectsAnOverlongNoteAndAnUnknownZone() {
    assertThatThrownBy(() -> ImportanceProperties.DEFAULT.overlay(
      new DaemonOverrides.Importance("x".repeat(2001), null, null, null, null)))
      .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("2000");
    assertThatThrownBy(() -> ImportanceProperties.DEFAULT.overlay(
      new DaemonOverrides.Importance(null, null, null, null, "Mars/Base")))
      .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("zone");
  }

  @Test
  void bindingABadZoneFallsBackToTheSystemZoneInsteadOfFailing() {
    var bound = bind(Map.of("pieria.importance.zone", "Europe/Kyev", "pieria.importance.deadline-days", "5"));

    assertThat(bound.zone()).isEmpty();
    assertThat(bound.zoneId()).isEqualTo(ZoneId.systemDefault());
    assertThat(bound.deadlineDays()).isEqualTo(5);
  }

  @Test
  void bindingAnOverlongNoteCutsItToTheLimitInsteadOfFailing() {
    var bound = bind(Map.of("pieria.importance.priorities", "x".repeat(2001)));

    assertThat(bound.priorities()).hasSize(ImportanceProperties.MAX_PRIORITIES_CHARS);
  }

  @Test
  void theHelpersHoldTheRulesBothPlacesUse() {
    assertThat(ImportanceProperties.knownZone("")).isTrue();
    assertThat(ImportanceProperties.knownZone(" Europe/Kyiv ")).isTrue();
    assertThat(ImportanceProperties.knownZone("Europe/Kyev")).isFalse();
    assertThat(ImportanceProperties.prioritiesFit("x".repeat(2000))).isTrue();
    assertThat(ImportanceProperties.prioritiesFit(" " + "x".repeat(2000) + " ")).isTrue();
    assertThat(ImportanceProperties.prioritiesFit("x".repeat(2001))).isFalse();
  }

  private static ImportanceProperties bind(Map<String, String> properties) {
    return new Binder(new MapConfigurationPropertySource(properties))
      .bind("pieria.importance", ImportanceProperties.class)
      .get();
  }

  @Test
  void acceptsANoteOfExactlyTheLimit() {
    var e = ImportanceProperties.DEFAULT.overlay(
      new DaemonOverrides.Importance("x".repeat(ImportanceProperties.MAX_PRIORITIES_CHARS), null, null, null, null));
    assertThat(e.priorities()).hasSize(2000);
  }

  @Test
  void clampsNonsenseToSafeMinimums() {
    var p = new ImportanceProperties(null, -1, -1, -1, null, 0, 0, 0, true);
    assertThat(List.of(p.deadlineDays(), p.scheduledDays(), p.overdueDays())).containsOnly(0);
    assertThat(List.of(p.batchSize(), p.maxAttempts())).containsOnly(1);
    assertThat(p.pollMs()).isEqualTo(1L);
    assertThat(p.priorities()).isEmpty();
    assertThat(p.zone()).isEmpty();
  }

  @Test
  void stripsTheNoteAndTheZone() {
    var p = new ImportanceProperties("  Family first \n", 3, 2, 7, " Europe/Kyiv ", 20, 3, 5000, true);
    assertThat(p.priorities()).isEqualTo("Family first");
    assertThat(p.zone()).isEqualTo("Europe/Kyiv");
  }
}
