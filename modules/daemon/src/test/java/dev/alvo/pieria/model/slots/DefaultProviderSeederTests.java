package dev.alvo.pieria.model.slots;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultProviderSeederTests {

  @Test
  void freshInstallSeedsShippedDefaults() {
    InMemoryProviderRepository repo = new InMemoryProviderRepository();

    new DefaultProviderSeeder(repo, DefaultProviderSeeder.BASE_URL).seedIfEmpty();

    assertThat(repo.providers()).hasSize(1);
    ProviderConnection provider = repo.providers().getFirst();
    assertThat(provider.id()).isNotBlank();
    assertThat(provider.name()).isEqualTo("ollama");
    assertThat(provider.dialect()).isEqualTo(ProviderDialect.OPENAI);
    assertThat(provider.baseUrl()).isEqualTo("http://127.0.0.1:11434");
    assertThat(provider.apiKey()).isEqualTo("ollama");
    assertThat(provider.apiVersion()).isEqualTo("2024-10-21");
    assertThat(provider.maxConcurrentCalls()).isEqualTo(8);

    Map<Slot, ModelAssignment> primaries = repo.assignments().stream()
      .peek(s -> assertThat(s.pending()).isFalse())
      .map(StoredAssignment::assignment)
      .peek(a -> assertThat(a.role()).isEqualTo(SlotRole.PRIMARY))
      .peek(a -> assertThat(a.providerId()).isEqualTo(provider.id()))
      .collect(Collectors.toMap(ModelAssignment::slot, a -> a));
    assertThat(primaries).hasSize(3);
    assertThat(primaries.get(Slot.SMALL).model()).isEqualTo("qwen3.5:9b-mlx");
    assertThat(primaries.get(Slot.BIG).model()).isEqualTo("gemma4:12b-mlx");
    assertThat(primaries.get(Slot.EMBEDDING).model()).isEqualTo("mxbai-embed-large");
    assertThat(primaries.get(Slot.EMBEDDING).embeddingDimension()).isEqualTo(1024);
    assertThat(primaries.get(Slot.SMALL).embeddingDimension()).isNull();
    assertThat(primaries.get(Slot.SMALL).disabledEffort()).isEqualTo("none");
    assertThat(primaries.get(Slot.SMALL).enabledEffort()).isEmpty();
    assertThat(primaries.values()).allSatisfy(a -> {
      assertThat(a.inputPricePerMillion()).isZero();
      assertThat(a.outputPricePerMillion()).isZero();
    });
  }

  @Test
  void doesNothingWhenProvidersExist() {
    InMemoryProviderRepository repo = new InMemoryProviderRepository();
    repo.insertProvider(new ProviderConnection(null, "mine", ProviderDialect.OPENAI, "https://api.example.com",
      "k", "", 4));

    new DefaultProviderSeeder(repo, DefaultProviderSeeder.BASE_URL).seedIfEmpty();

    assertThat(repo.providers()).extracting(ProviderConnection::name).containsExactly("mine");
    assertThat(repo.assignments()).isEmpty();
  }

  @Test
  void ignoresOldProviderKeys() {
    InMemoryProviderRepository repo = new InMemoryProviderRepository();
    new ApplicationContextRunner()
      .withPropertyValues("pieria.provider.base-url=https://x", "pieria.provider.name=old",
        "pieria.model.extraction-model=old-small")
      .withBean(ProviderRepository.class, () -> repo)
      .withBean(DefaultProviderSeeder.class)
      .run(context -> context.getBean(DefaultProviderSeeder.class).seedIfEmpty());

    List<ProviderConnection> providers = repo.providers();
    assertThat(providers).extracting(ProviderConnection::name).containsExactly("ollama");
    assertThat(providers.getFirst().baseUrl()).isEqualTo("http://127.0.0.1:11434");
    assertThat(repo.assignments()).extracting(s -> s.assignment().model()).doesNotContain("old-small");
  }
}
