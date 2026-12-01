package dev.alvo.pieria.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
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
  void eachLegacyKeyWarnsWhereToRenameItInAFixedOrder() {
    MockEnvironment env = new MockEnvironment()
      .withProperty("pieria.reminiscence.parallelism", "16")
      .withProperty("pieria.reminiscence.scan-page-size", "100")
      .withProperty("pieria.reminiscence.batch-char-budget", "3000")
      .withProperty("pieria.reminiscence.batch-size", "4");
    Logger logger = (Logger) LoggerFactory.getLogger(LegacyReminiscenceKeysPostProcessor.class);
    ListAppender<ILoggingEvent> warnings = new ListAppender<>();
    warnings.start();
    logger.addAppender(warnings);
    try {
      processor.postProcessEnvironment(env, application);
    } finally {
      logger.detachAppender(warnings);
    }

    List<String> messages = warnings.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    assertThat(messages).containsExactly(
      "pieria.reminiscence.batch-size is deprecated; rename it to pieria.sleep.graph-batch-size in pieria.properties",
      "pieria.reminiscence.batch-char-budget is deprecated; rename it to pieria.sleep.graph-batch-char-budget in pieria.properties",
      "pieria.reminiscence.scan-page-size is deprecated; rename it to pieria.sleep.scan-page-size in pieria.properties",
      "pieria.reminiscence.parallelism is deprecated; rename it to pieria.sleep.parallelism in pieria.properties");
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
