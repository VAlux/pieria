package dev.alvo.pieria.config;

import dev.alvo.pieria.config.model.DaemonOverrides;
import dev.alvo.pieria.config.toml.ConfigCodec;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WikiPropertiesTests {
  @Test void defaultsMatchTheSpec() {
    assertThat(WikiProperties.DEFAULT).isEqualTo(new WikiProperties(false, 5, 80, 20, 12000, 3000, 300, 0.2, 30, 300, 40, 30));
  }

  @Test void overlayAppliesOnlyPerProfileKeys() {
    WikiProperties p = WikiProperties.DEFAULT.overlay(new DaemonOverrides.Wiki(true, 3, null, 7));
    assertThat(p).isEqualTo(new WikiProperties(true, 3, 80, 7, 12000, 3000, 300, 0.2, 30, 300, 40, 30));
    assertThat(p.overrides()).isEqualTo(new DaemonOverrides.Wiki(true, 3, 80, 7));
  }

  @Test void invalidBudgetsAreRejected() {
    assertThatThrownBy(() -> new WikiProperties(false, 1, 200, 20, 12000, 3000, 300, 0.2, 30, 300, 40, 30)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new WikiProperties(false, 5, 0, 20, 12000, 3000, 300, 0.2, 30, 300, 40, 30)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new WikiProperties(false, 5, 200, -1, 12000, 3000, 300, 0.2, 30, 300, 40, 30)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new WikiProperties(false, 5, 200, 20, 999, 3000, 300, 0.2, 30, 300, 40, 30)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new WikiProperties(false, 5, 200, 20, 12000, 3000, 300, 0.0, 30, 300, 40, 30)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new WikiProperties(false, 5, 200, 20, 12000, 3000, 300, 1.1, 30, 300, 40, 30)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void storedOverridesWithV1KeysStillDeserialize() {
    DaemonOverrides.Wiki wiki = ConfigCodec.bind(
      ConfigCodec.parseJson("{\"enabled\":true,\"semanticAdmit\":0.8,\"splitSources\":80,\"max-sources\":40}"),
      DaemonOverrides.Wiki.class);
    assertThat(wiki).isEqualTo(new DaemonOverrides.Wiki(true, null, null, null));
  }

  @Test void curationDefaultsAndValidation() {
    WikiProperties d = WikiProperties.DEFAULT;
    assertThat(d.curationCandidates()).isEqualTo(300);
    assertThat(d.curationBatch()).isEqualTo(40);
    assertThat(d.recurateDays()).isEqualTo(30);
    assertThat(d.maxPages()).isEqualTo(80);
    assertThatThrownBy(() -> new WikiProperties(false, 5, 80, 20, 12000, 3000, 300, 0.2, 30, 300, 0, 30)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new WikiProperties(false, 5, 80, 20, 12000, 3000, 300, 0.2, 30, 300, 101, 30)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new WikiProperties(false, 5, 80, 20, 12000, 3000, 300, 0.2, 30, 0, 40, 30)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new WikiProperties(false, 5, 80, 20, 12000, 3000, 300, 0.2, 30, 300, 40, 0)).isInstanceOf(IllegalArgumentException.class);
  }
}
