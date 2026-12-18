package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.api.response.Citation;
import dev.alvo.pieria.api.response.DerivedSource;
import dev.alvo.pieria.api.response.MemoryResponse;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryResponseConverterTests {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private final MemoryResponseConverter converter = new MemoryResponseConverter();

  private static Memory memory(String payload) {
    return Memory.of(MemoryType.FACT, "the figure is 14", "doc:doc-1", null, payload);
  }

  @Test
  void aCitedMemoryCarriesItsCitation() {
    MemoryResponse response = converter.convert(memory(
      "{\"citation\":{\"document_id\":\"doc-1\",\"format\":\"pdf\",\"title\":\"Q3 report.pdf\",\"part\":2,"
        + "\"label\":\"page 3\",\"locator\":{\"page\":3},\"url\":null}}"));

    assertThat(response.citation())
      .isEqualTo(new Citation("doc-1", "pdf", "Q3 report.pdf", 2, "page 3", Map.of("page", 3), null));
    JsonNode json = MAPPER.valueToTree(response).path("citation");
    assertThat(json.path("documentId").asString()).isEqualTo("doc-1");
    assertThat(json.path("locator").path("page").asInt()).isEqualTo(3);
    assertThat(json.has("url")).isFalse();
  }

  @Test
  void aMemoryWithoutACitationSerializesWithoutTheField() {
    for (String payload : new String[] {"{}", "not json", "{\"citation\":{\"title\":\"no id\"}}"}) {
      MemoryResponse response = converter.convert(memory(payload));

      assertThat(response.citation()).as(payload).isNull();
      assertThat(MAPPER.valueToTree(response).has("citation")).as(payload).isFalse();
    }
  }

  @Test
  void converterFillsDerivedFromFromThePayload() {
    MemoryResponse response = converter.convert(memory(
      "{\"derivedFrom\":[{\"sourceId\":\"jira-a\",\"harvester\":\"jira\",\"trust\":\"untrusted\"}]}"));

    assertThat(response.origin()).isNull();
    assertThat(response.derivedFrom()).containsExactly(new DerivedSource("jira-a", "jira", "untrusted"));
    assertThat(MAPPER.valueToTree(response).path("derivedFrom").get(0).path("sourceId").asString()).isEqualTo("jira-a");
    assertThat(MAPPER.valueToTree(converter.convert(memory("{}"))).has("derivedFrom")).isFalse();
    assertThat(converter.convert(memory("{}")).derivedFrom()).isNull();
  }
}
