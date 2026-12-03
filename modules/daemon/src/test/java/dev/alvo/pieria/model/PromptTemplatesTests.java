package dev.alvo.pieria.model;

import dev.alvo.pieria.tools.PromptTemplateLoader;
import dev.alvo.pieria.tools.Hash;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the wiring between {@link OpenAiModelGateway} call sites and the prompt template
 * resources under {@code prompts/}: every template name the gateway renders must resolve on the
 * classpath and be non-blank. A renamed or missing resource fails here instead of at runtime.
 */
class PromptTemplatesTests {

  @ParameterizedTest
  @ValueSource(strings = {
    "extract-unified",
    "verify-single",
    "verify-batch",
    "classify-single",
    "classify-batch",
    "extract-graph-single",
    "extract-graph-batch",
    "analyze-query",
    "synthesize-recall",
    "profile-synthesis-guidance",
    "summarize-code-file",
    "summarize-code-module",
    "summarize-code-architecture",
    "judge-answer",
    "judge-evidence-support",
    "assess-importance",
    "assess-importance-source-guidance"
  })
  void templateResolvesAndIsNonBlank(String name) {
    assertThat(PromptTemplateLoader.load(name)).isNotBlank();
  }

  /**
   * The graph templates take the per-memory caps as placeholders. An unsubstituted {@code {{...}}}
   * would reach the model as literal text, so assert both are declared and both get filled.
   */
  @ParameterizedTest
  @ValueSource(strings = {"extract-graph-single", "extract-graph-batch"})
  void graphTemplatesDeclareAndSubstituteTheCapPlaceholders(String name) {
    assertThat(PromptTemplateLoader.load(name)).contains("{{maxEntities}}", "{{maxTriples}}");

    String rendered = PromptTemplateLoader.render(name, java.util.Map.of(
      "content", "body", "memories", "1. body", "maxEntities", "3", "maxTriples", "3"));
    assertThat(rendered).doesNotContain("{{");
  }

  /**
   * The importance feature adds prompts but must not touch the ones recall, ingest and verification
   * already depend on: any edit to these seven changes behaviour that the feature promised to leave
   * alone.
   */
  @ParameterizedTest
  @CsvSource({
    "extract-unified,e9930ee28377ef680753b41a20028db62251b46cb56b772c74ca359f0b1f4021",
    "verify-single,905af8f4bb62fe8ba5a52f164570ad5e72d952e927ec293bd5e823d202b80841",
    "verify-batch,3f28fa6d8c423b7fa3183f297bc05bed9106caee09e1264b5d35558b255a0761",
    "synthesize-recall,6b5569fe5d19debe46e524fe7e446936756b288a9f47e8d71a1ea1ea952bcf3e",
    "rerank-candidates,94a1b001eee8ae6875a898786faf69e78ab6ed399aa48f4e9d34334d44028e9e",
    "source-extraction-guidance,af170b79521409bc1cdbadc3394f897916dde471a580b305e47060b4e0d66f4d",
    "source-synthesis-guidance,5661d80fdc5394ef34ce136cb519c6981af2766e9ac59e90c07da867f549a0c3"})
  void existingPromptsAreByteIdentical(String name, String sha256) {
    assertThat(Hash.sha256Hex(PromptTemplateLoader.load(name).getBytes(StandardCharsets.UTF_8)))
      .isEqualTo(sha256);
  }
}
