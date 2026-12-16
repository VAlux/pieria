package dev.alvo.pieria.cli.modules.stack;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ComposeTemplateTests {

  @Test
  void embeddedFileIsPinnedToDevInTestBuilds() {
    assertThat(ComposeTemplate.embedded().pinnedTag()).isEqualTo("dev");
  }

  @Test
  void renderPrependsTheHeaderAndKeepsTheDefaults() {
    String out = ComposeTemplate.embedded().render(ManagedSettings.defaults());

    assertThat(out).startsWith(ComposeTemplate.HEADER)
      .contains("image: ghcr.io/valux/pieria-daemon:dev")
      .contains("image: ghcr.io/valux/pieria-console:dev")
      .contains("name: pieria")
      .doesNotContain("${PIERIA_VERSION");
  }

  @Test
  void renderAppliesRegistryAndTagOverrides() {
    String out = ComposeTemplate.embedded().render(new ManagedSettings("mirror.example/team", "v9.9.9.9"));

    assertThat(out).contains("image: mirror.example/team/pieria-daemon:v9.9.9.9")
      .contains("image: mirror.example/team/pieria-console:v9.9.9.9")
      .doesNotContain("ghcr.io/valux");
  }

  @Test
  void renderedTagFollowsTheOverride() {
    ComposeTemplate template = ComposeTemplate.embedded();

    assertThat(template.renderedTag(ManagedSettings.defaults())).isEqualTo("dev");
    assertThat(template.renderedTag(new ManagedSettings(null, "v1.0.0.0"))).isEqualTo("v1.0.0.0");
  }
}
