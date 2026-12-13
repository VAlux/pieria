package dev.alvo.pieria.model.provider;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientAsync;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderDialect;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.Set;

/**
 * Isolates the wire-dialect differences between model providers behind one seam: transport client
 * construction, per-call chat options, and model discovery. The gateway and
 * {@link dev.alvo.pieria.model.slots.SlotMemberFactory} depend only on this interface, so adding a new
 * provider dialect means adding one implementation rather than threading another dialect branch
 * through the gateway.
 *
 * <p>Each slot member carries the adapter for its provider's dialect, chosen by
 * {@link dev.alvo.pieria.model.slots.SlotMemberFactory}.
 */
public interface ModelProviderAdapter {

  /**
   * A new adapter for {@code dialect}.
   */
  static ModelProviderAdapter of(ProviderDialect dialect) {
    return dialect == ProviderDialect.AZURE ? new AzureModelProviderAdapter() : new OllamaModelProviderAdapter();
  }

  /**
   * Build the synchronous {@code com.openai} client for this dialect.
   */
  OpenAIClient buildSyncClient(ProviderConnection provider);

  /**
   * Build the asynchronous {@code com.openai} client for this dialect.
   */
  OpenAIClientAsync buildAsyncClient(ProviderConnection provider);

  /**
   * Build the per-call chat options for {@code stage} on {@code modelName}, applying whatever subset
   * of the reasoning control this dialect actually supports. {@code switches} says whether reasoning
   * is on for the stage; {@code disabledEffort} and {@code enabledEffort} are the efforts the serving
   * model's assignment sends when it is off or on.
   */
  OpenAiChatOptions.Builder chatOptions(String stage, String modelName, PieriaProperties.Model.Reasoning switches,
                                        String disabledEffort, String enabledEffort);

  /**
   * Model names the provider currently reports as available. Must never throw; return an empty set
   * when the dialect has no discovery endpoint or the probe fails.
   */
  Set<String> availableModels(ProviderConnection provider);

  /**
   * Whether this dialect has a model list for {@link #availableModels} to read. When it has none, an
   * empty set says nothing about what the provider serves, so readiness checks fall back to plain
   * reachability instead of reading it as "no model available".
   */
  default boolean listsModels() {
    return true;
  }
}
