package dev.alvo.pieria.cli.modules.stack;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ManagedSettingsTests {

  @TempDir
  Path dir;

  @Test
  void roundTripsThroughAPropertiesFile() throws IOException {
    Path file = dir.resolve("managed.properties");
    ManagedSettings settings = new ManagedSettings("mirror.example/team", "v1.2.3.4");

    settings.write(file);

    assertThat(ManagedSettings.read(file)).isEqualTo(settings);
  }

  @Test
  void defaultsRoundTripWithoutKeys() throws IOException {
    Path file = dir.resolve("managed.properties");

    ManagedSettings.defaults().write(file);

    assertThat(ManagedSettings.read(file)).isEqualTo(ManagedSettings.defaults());
  }

  @Test
  void missingFileReadsAsDefaults() throws IOException {
    assertThat(ManagedSettings.read(dir.resolve("absent.properties"))).isEqualTo(ManagedSettings.defaults());
  }

  @Test
  void blankValuesClearOverrides() {
    ManagedSettings settings = new ManagedSettings("mirror.example/team", "v1.0.0.0")
      .withImageTag("")
      .withRegistry(" ");

    assertThat(settings).isEqualTo(ManagedSettings.defaults());
  }

  @Test
  void effectiveRegistryFallsBackToGhcr() {
    assertThat(ManagedSettings.defaults().effectiveRegistry()).isEqualTo("ghcr.io/valux");
    assertThat(new ManagedSettings("mirror.example/team", null).effectiveRegistry()).isEqualTo("mirror.example/team");
  }
}
