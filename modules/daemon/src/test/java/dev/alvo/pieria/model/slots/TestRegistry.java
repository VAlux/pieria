package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.model.ProviderProbeService;

import java.time.Clock;
import java.util.List;

/**
 * Started {@link ModelSlotRegistry} instances over an in-memory repository, built through the public
 * constructor, for tests of the services that read the running slots.
 */
public final class TestRegistry {

  private TestRegistry() {
  }

  /**
   * A registry over the first-start seed: one local provider named {@code ollama} and the shipped
   * models, embedding {@code mxbai-embed-large} at 1024 dimensions.
   */
  public static ModelSlotRegistry seeded() {
    return started(new InMemoryProviderRepository());
  }

  /**
   * A registry whose three primaries run on one provider named {@code test-provider} at
   * {@code baseUrl}: models {@code small}, {@code large} and {@code embeddingModel} at {@code dimension}.
   */
  public static ModelSlotRegistry with(String baseUrl, ProviderDialect dialect, String embeddingModel,
                                       int dimension) {
    return with(emptySlots(), baseUrl, dialect, embeddingModel, dimension);
  }

  /**
   * As {@link #with(String, ProviderDialect, String, int)}, installing into {@code slots}.
   */
  public static ModelSlotRegistry with(ModelSlots slots, String baseUrl, ProviderDialect dialect,
                                       String embeddingModel, int dimension) {
    InMemoryProviderRepository repo = new InMemoryProviderRepository();
    repo.seed(new ProviderConnection("test", "test-provider", dialect, baseUrl, "test-key", "2024-10-21", 4),
      List.of(
        new ModelAssignment(Slot.SMALL, SlotRole.PRIMARY, "test", "small", "none", "", 0.0, 0.0, null),
        new ModelAssignment(Slot.BIG, SlotRole.PRIMARY, "test", "large", "none", "", 0.0, 0.0, null),
        new ModelAssignment(Slot.EMBEDDING, SlotRole.PRIMARY, "test", embeddingModel, "", "", 0.0, 0.0, dimension)));
    return started(repo, slots);
  }

  /**
   * Slots with nothing installed, at the default retry and cooldown.
   */
  public static ModelSlots emptySlots() {
    return new ModelSlots(new PieriaProperties(null, null, null, null, null, null), Clock.systemUTC());
  }

  /**
   * A started registry over {@code repo}, seeding it first when it holds no provider.
   */
  public static ModelSlotRegistry started(ProviderRepository repo) {
    return started(repo, emptySlots());
  }

  private static ModelSlotRegistry started(ProviderRepository repo, ModelSlots slots) {
    ModelSlotRegistry registry = new ModelSlotRegistry(repo, new SlotMemberFactory(WikiProperties.DEFAULT), slots,
      new DefaultProviderSeeder(repo, DefaultProviderSeeder.BASE_URL), new ProviderProbeService(repo));
    registry.start();
    return registry;
  }
}
