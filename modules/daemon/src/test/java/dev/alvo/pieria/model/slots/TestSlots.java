package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.model.provider.ModelProviderAdapter;
import dev.alvo.pieria.model.provider.OllamaModelProviderAdapter;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.time.Clock;

/**
 * Builds {@link ModelSlots} for gateway tests through its public constructor and {@link ModelSlots#install},
 * so a test hands the gateway fake clients the way it used to hand them to the gateway's constructor.
 */
public final class TestSlots {

  public static final String SMALL_MODEL = "extract-model";
  public static final String BIG_MODEL = "synth-model";
  public static final String EMBEDDING_MODEL = "embed";

  /**
   * Properties with every model setting at its default: three attempts per member, five-minute cooldown.
   */
  public static final PieriaProperties DEFAULT_PROPERTIES = new PieriaProperties(null, null, null,
    new PieriaProperties.Model(SMALL_MODEL, BIG_MODEL, EMBEDDING_MODEL, 1024, 4, null, null, null),
    null, null, null);

  private TestSlots() {
  }

  /**
   * Three primary-only slots on one local OpenAI-dialect provider, with models {@code extract-model},
   * {@code synth-model} and {@code embed}. {@code big} also serves the wiki.
   */
  public static ModelSlots of(ChatClient small, ChatClient big, EmbeddingModel embedding) {
    return of(small, big, embedding, new OllamaModelProviderAdapter(), "none", "");
  }

  /**
   * As {@link #of(ChatClient, ChatClient, EmbeddingModel)} with one dialect adapter and the reasoning
   * efforts every assignment carries.
   */
  public static ModelSlots of(ChatClient small, ChatClient big, EmbeddingModel embedding,
                              ModelProviderAdapter adapter, String disabledEffort, String enabledEffort) {
    ProviderConnection provider = provider("test", 4);
    ModelSlots slots = slots(DEFAULT_PROPERTIES);
    slots.install(new SlotSnapshot(Slot.SMALL, member(Slot.SMALL, SlotRole.PRIMARY, provider, adapter, SMALL_MODEL,
      disabledEffort, enabledEffort, small, null), null));
    slots.install(new SlotSnapshot(Slot.BIG, member(Slot.BIG, SlotRole.PRIMARY, provider, adapter, BIG_MODEL,
      disabledEffort, enabledEffort, big, null), null));
    slots.install(new SlotSnapshot(Slot.EMBEDDING, member(Slot.EMBEDDING, SlotRole.PRIMARY, provider, adapter,
      EMBEDDING_MODEL, disabledEffort, enabledEffort, null, embedding), null));
    return slots;
  }

  /**
   * Empty slots under {@code properties}' retry and cooldown, for a test that installs its own snapshots.
   */
  public static ModelSlots slots(PieriaProperties properties) {
    return new ModelSlots(properties, Clock.systemUTC());
  }

  /**
   * A local OpenAI-dialect provider that no test ever reaches.
   */
  public static ProviderConnection provider(String id, int maxConcurrentCalls) {
    return new ProviderConnection(id, "provider-" + id, ProviderDialect.OPENAI, "http://127.0.0.1:11434",
      "key-" + id, "2024-10-21", maxConcurrentCalls);
  }

  /**
   * One member; {@code chat} serves both chat and wiki calls.
   */
  public static SlotMember member(Slot slot, SlotRole role, ProviderConnection provider, ModelProviderAdapter adapter,
                                  String model, String disabledEffort, String enabledEffort, ChatClient chat,
                                  EmbeddingModel embedding) {
    return new SlotMember(new ServedBy(slot, role, provider.name(), model),
      new ModelAssignment(slot, role, provider.id(), model, disabledEffort, enabledEffort, 0.0, 0.0, null),
      provider, adapter, chat, chat, embedding);
  }

  /**
   * A chat client over {@code model} pinned to {@code modelName} with OpenAI-typed default options, as
   * the member factory builds them, so a runtime {@code reasoning_effort} survives the options merge.
   */
  public static ChatClient chat(ChatModel model, String modelName) {
    return ChatClient.builder(model).defaultOptions(OpenAiChatOptions.builder().model(modelName)).build();
  }
}
