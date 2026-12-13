package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.model.provider.AzureModelProviderAdapter;
import dev.alvo.pieria.model.provider.OllamaModelProviderAdapter;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which clients a member gets for its slot, and which dialect adapter its provider selects. Building a
 * member opens no connection, so the providers here are never reached.
 */
class SlotMemberFactoryTests {

  private final SlotMemberFactory factory = new SlotMemberFactory(TestSlots.DEFAULT_PROPERTIES, WikiProperties.DEFAULT);

  @Test
  void aBigMemberGetsChatAndWikiClients() {
    SlotMember member = factory.build(assignment(Slot.BIG, SlotRole.FALLBACK, "large"), TestSlots.provider("p1", 4));

    assertThat(member.chat()).isNotNull();
    assertThat(member.wikiChat()).isNotNull().isNotSameAs(member.chat());
    assertThat(member.embedding()).isNull();
    assertThat(member.servedBy()).isEqualTo(new ServedBy(Slot.BIG, SlotRole.FALLBACK, "provider-p1", "large"));
    assertThat(member.adapter()).isInstanceOf(OllamaModelProviderAdapter.class);
  }

  @Test
  void aSmallMemberHasNoWikiClient() {
    SlotMember member = factory.build(assignment(Slot.SMALL, SlotRole.PRIMARY, "small"), TestSlots.provider("p1", 4));

    assertThat(member.chat()).isNotNull();
    assertThat(member.wikiChat()).isNull();
    assertThat(member.embedding()).isNull();
  }

  @Test
  void anEmbeddingMemberGetsOnlyAnEmbeddingModel() {
    SlotMember member = factory.build(assignment(Slot.EMBEDDING, SlotRole.PRIMARY, "embed"), TestSlots.provider("p1", 4));

    assertThat(member.embedding()).isNotNull();
    assertThat(member.chat()).isNull();
    assertThat(member.wikiChat()).isNull();
  }

  @Test
  void anAzureProviderGetsTheAzureAdapter() {
    ProviderConnection azure = new ProviderConnection("az", "azure", ProviderDialect.AZURE,
      "https://example.openai.azure.com", "key", "2024-10-21", 4);

    SlotMember member = factory.build(assignment(Slot.SMALL, SlotRole.PRIMARY, "deployment"), azure);

    assertThat(member.adapter()).isInstanceOf(AzureModelProviderAdapter.class);
  }

  private static ModelAssignment assignment(Slot slot, SlotRole role, String model) {
    return new ModelAssignment(slot, role, "p1", model, "none", "", 0.0, 0.0, null);
  }
}
