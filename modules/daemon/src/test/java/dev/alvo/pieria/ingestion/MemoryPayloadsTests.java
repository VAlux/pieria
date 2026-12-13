package dev.alvo.pieria.ingestion;

import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryPayloadsTests {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void generatedByIsAddedAsAList() throws Exception {
    Set<ServedBy> served = new LinkedHashSet<>(List.of(
      new ServedBy(Slot.SMALL, SlotRole.PRIMARY, "local", "qwen"),
      new ServedBy(Slot.SMALL, SlotRole.FALLBACK, "cloud", "gpt-mini")));

    String out = MemoryPayloads.withGeneratedBy("{\"stated_at\":\"2023-05-25T13:14:00Z\"}", served);

    JsonNode json = MAPPER.readTree(out);
    assertThat(json.get("stated_at").asText()).isEqualTo("2023-05-25T13:14:00Z");
    JsonNode list = json.get("generated_by");
    assertThat(list.isArray()).isTrue();
    assertThat(list).hasSize(2);
    assertThat(list.get(0).get("slot").asText()).isEqualTo("small");
    assertThat(list.get(0).get("role").asText()).isEqualTo("primary");
    assertThat(list.get(0).get("provider").asText()).isEqualTo("local");
    assertThat(list.get(0).get("model").asText()).isEqualTo("qwen");
    assertThat(list.get(1).get("role").asText()).isEqualTo("fallback");
  }

  @Test
  void nonObjectPayloadUnchanged() {
    Set<ServedBy> served = Set.of(new ServedBy(Slot.SMALL, SlotRole.PRIMARY, "local", "qwen"));

    assertThat(MemoryPayloads.withGeneratedBy("[1,2]", served)).isEqualTo("[1,2]");
    assertThat(MemoryPayloads.withGeneratedBy("not json", served)).isEqualTo("not json");
  }

  @Test
  void emptyCollectionLeavesPayloadUnchanged() {
    assertThat(MemoryPayloads.withGeneratedBy("{\"a\":1}", Set.of())).isEqualTo("{\"a\":1}");
  }
}
