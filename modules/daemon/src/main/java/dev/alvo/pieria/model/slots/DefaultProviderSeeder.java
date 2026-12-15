package dev.alvo.pieria.model.slots;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Creates the shipped local Ollama provider and the three slot primaries on a first start, when no
 * provider has been saved yet. The seed URL can be set for a fresh deployment.
 */
@Component
public class DefaultProviderSeeder {

  static final String NAME = "ollama";
  static final String BASE_URL = "http://127.0.0.1:11434";
  static final String API_KEY = "ollama";
  static final String API_VERSION = "2024-10-21";
  static final int MAX_CONCURRENT_CALLS = 8;
  static final String SMALL_MODEL = "qwen3.5:9b-mlx";
  static final String BIG_MODEL = "gemma4:12b-mlx";
  static final String EMBEDDING_MODEL = "mxbai-embed-large";
  static final int EMBEDDING_DIMENSION = 1024;
  static final String DISABLED_EFFORT = "none";
  static final String ENABLED_EFFORT = "";

  private static final Logger LOGGER = LoggerFactory.getLogger(DefaultProviderSeeder.class);

  private final ProviderRepository repo;
  private final String baseUrl;

  public DefaultProviderSeeder(ProviderRepository repo,
                               @Value("${pieria.model.seed-ollama-url:" + BASE_URL + "}") String baseUrl) {
    this.repo = repo;
    this.baseUrl = baseUrl;
  }

  private static ModelAssignment primary(Slot slot, String providerId, String model, Integer dimension) {
    return new ModelAssignment(slot, SlotRole.PRIMARY, providerId, model, DISABLED_EFFORT, ENABLED_EFFORT, 0.0, 0.0,
      dimension);
  }

  /**
   * Seeds the default provider and primaries in one transaction when the provider table is empty.
   *
   * @return whether it seeded
   */
  public boolean seedIfEmpty() {
    if (repo.hasProviders()) {
      return false;
    }
    String id = UUID.randomUUID().toString();
    ProviderConnection provider = new ProviderConnection(id, NAME, ProviderDialect.OPENAI, baseUrl, API_KEY,
      API_VERSION, MAX_CONCURRENT_CALLS);
    repo.seed(provider, List.of(
      primary(Slot.SMALL, id, SMALL_MODEL, null),
      primary(Slot.BIG, id, BIG_MODEL, null),
      primary(Slot.EMBEDDING, id, EMBEDDING_MODEL, EMBEDDING_DIMENSION)));
    LOGGER.info("created the default model provider '{}' at {}: small={}, big={}, embedding={} ({} dimensions)",
      NAME, baseUrl, SMALL_MODEL, BIG_MODEL, EMBEDDING_MODEL, EMBEDDING_DIMENSION);
    return true;
  }
}
