package dev.alvo.pieria.config;

import dev.alvo.pieria.model.OpenAiModelGateway;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.TypeReference;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards against native-image regressions: every structured-output record nested in
 * {@link OpenAiModelGateway} is parsed from model JSON by reflection (Jackson via Spring AI's
 * BeanOutputConverter), so each must carry a reflection hint or the native daemon fails at runtime
 * with {@code UnsupportedFeatureError: Record components not available}. This runs on the JVM (where
 * reflection always works), catching a missing hint at test time instead of in the native binary.
 */
class DaemonNativeHintsTests {

  private static final String NATIVE_IMAGE_PROPERTIES =
    "META-INF/native-image/dev.alvo/pieria-daemon/native-image.properties";

  @Test
  void bundledManifestsAreRegisteredAsResources() {
    RuntimeHints hints = new RuntimeHints();
    new DaemonNativeHints().registerHints(hints, getClass().getClassLoader());

    assertThat(RuntimeHintsPredicates.resource().forResource("bundled-harvesters/html/harvester.toml").test(hints)).isTrue();
  }

  @Test
  void everyStructuredOutputRecordIsRegisteredForNativeReflection() {
    RuntimeHints hints = new RuntimeHints();
    new DaemonNativeHints().registerHints(hints, getClass().getClassLoader());

    for (Class<?> nested : OpenAiModelGateway.class.getDeclaredClasses()) {
      if (nested.isRecord()) {
        assertThat(RuntimeHintsPredicates.reflection().onType(nested).test(hints))
          .as("missing native reflection hint for %s — add it to "
            + "DaemonNativeHints.modelGatewayDtoTypes()", nested.getName())
          .isTrue();
      }
    }
  }

  /**
   * The four config-page response types are only ever returned as {@code JsonNode} (via {@code
   * ConfigCodec.toNode(...)}), so Spring's {@code ControllerMappingReflectiveProcessor} — which
   * reads a controller method's declared return type — never sees them. Without an explicit hint
   * here, each endpoint throws {@code MissingReflectionRegistrationError} on first call in native.
   */
  @Test
  void everyConfigResponseTypeIsRegisteredForNativeReflection() {
    RuntimeHints hints = new RuntimeHints();
    new DaemonNativeHints().registerHints(hints, getClass().getClassLoader());

    Class<?>[] configResponseTypes = {
      dev.alvo.pieria.config.schema.ConfigField.class,
      GlobalConfigEntry.class,
      GlobalConfigService.ApplyResult.class,
      ProfileConfigDetail.class
    };
    for (Class<?> type : configResponseTypes) {
      assertThat(RuntimeHintsPredicates.reflection().onType(type).test(hints))
        .as("missing native reflection hint for %s — add it to "
          + "DaemonNativeHints.configModelTypes()", type.getName())
        .isTrue();
    }
  }

  /**
   * The sleep task result is serialized with {@code ObjectMapper.valueToTree(...)}, which Spring's
   * controller processing never sees, so every record it writes needs an explicit hint.
   */
  @Test
  void everySleepResultAndResponseTypeIsRegisteredForNativeReflection() {
    RuntimeHints hints = new RuntimeHints();
    new DaemonNativeHints().registerHints(hints, getClass().getClassLoader());

    Class<?>[] sleepTypes = {
      dev.alvo.pieria.api.response.SleepResult.class,
      dev.alvo.pieria.api.response.SleepResult.Graph.class,
      dev.alvo.pieria.api.response.SleepResult.Contradictions.class,
      dev.alvo.pieria.api.response.SleepResult.Clusters.class,
      dev.alvo.pieria.graph.GraphAdoptionResult.class,
      dev.alvo.pieria.api.response.SleepStartResponse.class,
      dev.alvo.pieria.api.response.SleepStatusResponse.class,
      dev.alvo.pieria.api.response.SleepRunResponse.class,
      dev.alvo.pieria.api.response.SleepRunListResponse.class
    };
    for (Class<?> type : sleepTypes) {
      assertThat(RuntimeHintsPredicates.reflection().onType(type).test(hints))
        .as("missing native reflection hint for %s — add it to DaemonNativeHints.sleepTypes()", type.getName())
        .isTrue();
    }
  }

  /**
   * The OpenAI SDK deserializes non-2xx provider bodies into {@code com.openai.models.ErrorObject}
   * via a non-public {@code @JsonCreator} and a private {@code @JsonAnySetter}. Without declared-member
   * hints the native daemon throws {@code MissingReflectionRegistrationError} (an {@code Error}, so the
   * SDK's {@code catch (Exception)} misses it) on every provider error, masking the real HTTP failure.
   */
  @Test
  void openAiErrorBodyModelIsRegisteredWithDeclaredMembers() {
    RuntimeHints hints = new RuntimeHints();
    new DaemonNativeHints().registerHints(hints, getClass().getClassLoader());

    TypeReference errorObject = TypeReference.of("com.openai.models.ErrorObject");
    assertThat(RuntimeHintsPredicates.reflection()
      .onType(errorObject)
      .withMemberCategories(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS, MemberCategory.INVOKE_DECLARED_METHODS)
      .test(hints))
      .as("com.openai.models.ErrorObject needs declared-constructor + declared-method hints so the "
        + "SDK can parse provider error bodies in the native daemon")
      .isTrue();
  }

  @Test
  void pdfBoxNativeRuntimeRequirementsAreConfigured() throws IOException {
    Properties properties = new Properties();
    try (InputStream in = getClass().getClassLoader().getResourceAsStream(NATIVE_IMAGE_PROPERTIES)) {
      assertThat(in).as("missing %s", NATIVE_IMAGE_PROPERTIES).isNotNull();
      properties.load(in);
    }

    assertThat(properties.getProperty("Args"))
      .as("PDFBox needs Windows-1252 without capturing PDFBox or logging state in the image heap")
      .contains("-H:+AddAllCharsets")
      .doesNotContain("--initialize-at-build-time=org.apache.pdfbox")
      .doesNotContain("org.apache.commons.logging")
      .doesNotContain("ch.qos.logback");
  }

  @Test
  void pdfBoxIncludesTheNativeImageInitializationFix() {
    assertThat(PDDocument.class.getPackage().getImplementationVersion())
      .as("PDFBox 3.0.8 contains PDFBOX-6214 and no longer warms up AWT in PDDocument.<clinit>")
      .isEqualTo("3.0.8");
  }
}
