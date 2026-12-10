package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.api.response.Citation;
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
}
