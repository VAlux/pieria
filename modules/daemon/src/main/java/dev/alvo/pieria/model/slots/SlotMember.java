package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.model.provider.ModelProviderAdapter;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;

/**
 * One model ready to serve one role of one slot: its assignment, the provider it runs on, and the
 * clients built for it. {@code chat} and {@code wikiChat} are set only for the chat slots;
 * {@code embedding} only for {@link Slot#EMBEDDING}.
 */
public record SlotMember(ServedBy servedBy, ModelAssignment assignment, ProviderConnection provider,
                         ModelProviderAdapter adapter, ChatClient chat, ChatClient wikiChat,
                         EmbeddingModel embedding) {
}
