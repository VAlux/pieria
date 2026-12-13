package dev.alvo.pieria.model;

import com.openai.client.OpenAIClient;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.embeddings.EmbeddingCreateParams;
import dev.alvo.pieria.model.provider.ModelProviderAdapter;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderRepository;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.tools.ProviderUrls;
import org.springframework.stereotype.Service;

import java.time.Duration;

/**
 * Tries one model for one slot with one minimal call, so a provider and model can be checked before
 * they are saved. A chat probe spends a handful of tokens; an embedding probe embeds one word and
 * reports the vector width.
 *
 * <p>A provider with no API key that carries a saved provider's id borrows the saved key, but only
 * when its base URL is the saved one: a saved key is never sent to another host.
 */
@Service
public class ProviderProbeService {

  static final Duration TIMEOUT = Duration.ofSeconds(15);

  private static final String KEY_REQUIRED =
    "Enter the API key for this base URL; the saved key is only sent to the saved base URL.";

  private final ProviderRepository providers;

  public ProviderProbeService(ProviderRepository providers) {
    this.providers = providers;
  }

  /**
   * @param tier                the slot probed, in wire form
   * @param errorKind           {@code unauthorized}, {@code not_found}, {@code rate_limited},
   *                            {@code unreachable}, {@code api_key_required} or {@code error}
   * @param embeddingDimensions the vector width an embedding probe returned
   * @param dimensionMatches    whether that width equals an expected one; the probe itself leaves it
   *                            {@code null}
   */
  public record TierResult(String tier, String model, boolean reachable, long latencyMs, String errorKind,
                           String error, Integer embeddingDimensions, Boolean dimensionMatches) {

    static TierResult failed(String tier, String model, long latencyMs, String kind, String error) {
      return new TierResult(tier, model, false, latencyMs, kind, error, null, null);
    }

    /**
     * This result with {@code dimensionMatches} set against {@code expected}, when it carries a width.
     */
    public TierResult comparedTo(int expected) {
      return embeddingDimensions == null ? this : new TierResult(tier, model, reachable, latencyMs, errorKind, error,
        embeddingDimensions, embeddingDimensions == expected);
    }
  }

  /**
   * Probes {@code model} for {@code slot} on {@code provider}. Never throws for a provider failure;
   * the result says what kind of failure it was ({@link ModelFailures#summary}), without the
   * provider's text, the key or the host.
   */
  public TierResult probe(ProviderConnection provider, Slot slot, String model) {
    String tier = slot.wire();
    ProviderConnection target = withUsableKey(provider);
    if (target == null) {
      return TierResult.failed(tier, model, 0, "api_key_required", KEY_REQUIRED);
    }
    long start = System.nanoTime();
    try {
      OpenAIClient client = ModelProviderAdapter.of(target.dialect()).buildSyncClient(target)
        .withOptions(o -> o.maxRetries(0).timeout(TIMEOUT));
      return slot == Slot.EMBEDDING ? embed(client, model, start) : chat(client, tier, model, start);
    } catch (RuntimeException e) {
      return TierResult.failed(tier, model, millis(start), kind(e), ModelFailures.summary(e));
    }
  }

  /**
   * {@code provider} itself when it has a key or is not saved; with the saved key when its base URL is
   * the saved one; {@code null} when the saved key would go to another host.
   */
  private ProviderConnection withUsableKey(ProviderConnection provider) {
    if (!blank(provider.apiKey()) || provider.id() == null) {
      return provider;
    }
    ProviderConnection saved = providers.provider(provider.id()).orElse(null);
    if (saved == null) {
      return provider;
    }
    if (!ProviderUrls.sameRoot(saved.baseUrl(), provider.baseUrl())) {
      return null;
    }
    return new ProviderConnection(provider.id(), provider.name(), provider.dialect(), provider.baseUrl(),
      saved.apiKey(), provider.apiVersion(), provider.maxConcurrentCalls());
  }

  private static TierResult chat(OpenAIClient client, String tier, String model, long start) {
    client.chat().completions().create(ChatCompletionCreateParams.builder()
      .model(model)
      .addUserMessage("Reply with OK.")
      .maxCompletionTokens(16)
      .build());
    return new TierResult(tier, model, true, millis(start), null, null, null, null);
  }

  private static TierResult embed(OpenAIClient client, String model, long start) {
    var response = client.embeddings().create(EmbeddingCreateParams.builder().model(model).input("ping").build());
    int width = response.data().isEmpty() ? 0 : response.data().getFirst().embedding().size();
    return new TierResult(Slot.EMBEDDING.wire(), model, true, millis(start), null, null, width, null);
  }

  private static String kind(Throwable e) {
    for (Throwable c = e; c != null && c != c.getCause(); c = c.getCause()) {
      if (c instanceof OpenAIServiceException http) {
        return switch (http.statusCode()) {
          case 401, 403 -> "unauthorized";
          case 404 -> "not_found";
          case 429 -> "rate_limited";
          default -> "error";
        };
      }
    }
    return ModelFailures.isTransient(e) || ModelFailures.describe(e).startsWith("cannot reach") ? "unreachable" : "error";
  }

  private static long millis(long start) {
    return (System.nanoTime() - start) / 1_000_000;
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }
}
