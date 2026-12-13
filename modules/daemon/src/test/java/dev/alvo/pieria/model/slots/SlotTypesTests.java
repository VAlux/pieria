package dev.alvo.pieria.model.slots;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SlotTypesTests {

  @Test
  void providerConnectionNeverPrintsItsKey() {
    var p = new ProviderConnection("id1", "remote", ProviderDialect.OPENAI, "https://api.example.com", "sk-secret", "2024-10-21", 24);
    assertThat(p.toString()).doesNotContain("sk-secret").contains("apiKey=***");
  }

  @Test
  void wireFormsRoundTrip() {
    assertThat(Slot.fromWire("small")).isEqualTo(Slot.SMALL);
    assertThat(SlotRole.FALLBACK.wire()).isEqualTo("fallback");
    assertThat(ProviderDialect.fromWire("azure")).isEqualTo(ProviderDialect.AZURE);
    assertThatThrownBy(() -> Slot.fromWire("medium")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void costIsPerMillionTokens() {
    var a = new ModelAssignment(Slot.BIG, SlotRole.PRIMARY, "p", "m", "none", "", 2.0, 8.0, null);
    assertThat(a.cost(1_000_000, 500_000)).isEqualTo(6.0);
  }

  @Test
  void servedByPayloadUsesWireForms() {
    var served = new ServedBy(Slot.EMBEDDING, SlotRole.FALLBACK, "remote", "m");
    assertThat(served.toPayload()).containsEntry("slot", "embedding").containsEntry("role", "fallback")
      .containsEntry("provider", "remote").containsEntry("model", "m");
  }

  @Test
  void connectionLoopbackFollowsBaseUrl() {
    var local = new ProviderConnection("1", "l", ProviderDialect.OPENAI, "http://localhost:11434", "k", "v", 1);
    assertThat(local.isLoopback()).isTrue();
  }
}
