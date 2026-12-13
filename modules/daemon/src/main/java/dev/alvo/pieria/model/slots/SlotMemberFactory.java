package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.model.provider.AzureModelProviderAdapter;
import dev.alvo.pieria.model.provider.ModelProviderAdapter;
import dev.alvo.pieria.model.provider.OllamaModelProviderAdapter;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Builds the clients one model needs to serve its slot role, against an explicitly constructed
 * {@code com.openai} client for its provider. Client construction and per-call chat options are
 * dialect-specific and delegated to the member's {@link ModelProviderAdapter}: see
 * {@link OllamaModelProviderAdapter} (any plain OpenAI-compatible endpoint) and
 * {@link AzureModelProviderAdapter} (Azure OpenAI / Microsoft Foundry).
 *
 * <p>A chat member gets a chat client pinned to its model. A {@link Slot#BIG} member also gets the
 * wiki client: no transport retries and the wiki timeout, because the durable wiki queue owns the
 * retry budget. An {@link Slot#EMBEDDING} member gets an embedding model and no chat client.
 */
@Component
public class SlotMemberFactory {

  private final Duration wikiTimeout;

  public SlotMemberFactory(PieriaProperties properties, WikiProperties wiki) {
    this.wikiTimeout = Duration.ofSeconds(wiki.timeoutSeconds());
  }

  private static ModelProviderAdapter adapterFor(ProviderDialect dialect) {
    return dialect == ProviderDialect.AZURE ? new AzureModelProviderAdapter() : new OllamaModelProviderAdapter();
  }

  private static ChatClient chatClient(OpenAiChatModel model, String modelName) {
    return ChatClient.builder(model)
      .defaultOptions(OpenAiChatOptions.builder().model(modelName))
      .build();
  }

  /**
   * The member serving {@code assignment} on {@code provider}. Building it opens no connection.
   */
  public SlotMember build(ModelAssignment assignment, ProviderConnection provider) {
    ModelProviderAdapter adapter = adapterFor(provider.dialect());
    ServedBy servedBy = new ServedBy(assignment.slot(), assignment.role(), provider.name(), assignment.model());
    String model = assignment.model();

    if (assignment.slot() == Slot.EMBEDDING) {
      OpenAiEmbeddingModel embedding = new OpenAiEmbeddingModel(adapter.buildSyncClient(provider), MetadataMode.EMBED,
        OpenAiEmbeddingOptions.builder().model(model).build());
      return new SlotMember(servedBy, assignment, provider, adapter, null, null, embedding);
    }

    OpenAiChatModel chatModel = OpenAiChatModel.builder()
      .openAiClient(adapter.buildSyncClient(provider))
      .openAiClientAsync(adapter.buildAsyncClient(provider))
      .options(OpenAiChatOptions.builder().model(model).build())
      .build();
    ChatClient wikiChat = null;
    if (assignment.slot() == Slot.BIG) {
      // The durable wiki queue owns retries. Suppress retries in the transport too, rather than
      // multiplying the queue's two attempts by the SDK's retry policy.
      OpenAiChatModel wikiModel = OpenAiChatModel.builder()
        .openAiClient(adapter.buildSyncClient(provider).withOptions(o -> o.maxRetries(0).timeout(wikiTimeout)))
        .openAiClientAsync(adapter.buildAsyncClient(provider).withOptions(o -> o.maxRetries(0).timeout(wikiTimeout)))
        .options(OpenAiChatOptions.builder().model(model).build())
        .build();
      wikiChat = chatClient(wikiModel, model);
    }
    return new SlotMember(servedBy, assignment, provider, adapter, chatClient(chatModel, model), wikiChat, null);
  }
}
