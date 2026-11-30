package dev.alvo.pieria.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class LegacyReminiscenceKeysPostProcessorTests {

  private final LegacyReminiscenceKeysPostProcessor processor = new LegacyReminiscenceKeysPostProcessor();
  private final SpringApplication application = new SpringApplication();

  @Test
  void legacyKeyFillsTheNewKeyWhenOnlyTheLegacyKeyIsSet() {
    MockEnvironment env = new MockEnvironment()
      .withProperty("pieria.reminiscence.parallelism", "16")
      .withProperty("pieria.reminiscence.batch-size", "4")
      .withProperty("pieria.reminiscence.batch-char-budget", "3000")
      .withProperty("pieria.reminiscence.scan-page-size", "100");

    processor.postProcessEnvironment(env, application);

    assertThat(env.getProperty("pieria.sleep.parallelism")).isEqualTo("16");
    assertThat(env.getProperty("pieria.sleep.graph-batch-size")).isEqualTo("4");
    assertThat(env.getProperty("pieria.sleep.graph-batch-char-budget")).isEqualTo("3000");
    assertThat(env.getProperty("pieria.sleep.scan-page-size")).isEqualTo("100");
  }

  @Test
  void theNewKeyWinsWhenBothAreSet() {
    MockEnvironment env = new MockEnvironment()
      .withProperty("pieria.reminiscence.parallelism", "16")
      .withProperty("pieria.sleep.parallelism", "4");

    processor.postProcessEnvironment(env, application);

    assertThat(env.getProperty("pieria.sleep.parallelism")).isEqualTo("4");
  }

  @Test
  void aLegacyKeyBeatsThePackagedDefaultOfTheNewKey() {
    MockEnvironment env = new MockEnvironment();
    env.getPropertySources().addLast(new MapPropertySource(
      "Config resource 'class path resource [application.properties]' via location 'optional:classpath:/'",
      Map.of("pieria.sleep.parallelism", "8")));
    env.getPropertySources().addFirst(new MapPropertySource("userFile",
      Map.of("pieria.reminiscence.parallelism", "16")));

    processor.postProcessEnvironment(env, application);

    assertThat(env.getProperty("pieria.sleep.parallelism")).isEqualTo("16");
  }

  @Test
  void nothingIsContributedWithoutLegacyKeys() {
    MockEnvironment env = new MockEnvironment().withProperty("pieria.sleep.parallelism", "4");

    processor.postProcessEnvironment(env, application);

    assertThat(env.getPropertySources().stream().map(s -> s.getName()))
      .doesNotContain(LegacyReminiscenceKeysPostProcessor.PROPERTY_SOURCE_NAME);
    assertThat(env.getProperty("pieria.sleep.parallelism")).isEqualTo("4");
  }
}
