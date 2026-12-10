package dev.alvo.pieria.retrieval.channel;

import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.retrieval.RetrievalChannel;
import dev.alvo.pieria.retrieval.RetrievalContext;
import dev.alvo.pieria.retrieval.model.RetrievalCandidate;
import dev.alvo.pieria.retrieval.model.RetrievalChannelType;
import dev.alvo.pieria.storage.MemoryStore;

import java.util.ArrayList;
import java.util.List;

/**
 * FTS over raw stored messages: a lower-priority safety net for verbatim details the extractor may
 * have generalized away. Surfaces active memories from matching sessions and verbatim evidence
 * from raw harvest sources.
 */
public final class MessageFtsChannel implements RetrievalChannel {

  private final MemoryStore store;

  public MessageFtsChannel(MemoryStore store) {
    this.store = store;
  }

  @Override
  public RetrievalChannelType type() {
    return RetrievalChannelType.FTS_MESSAGE;
  }

  @Override
  public List<RetrievalCandidate> retrieve(RetrievalContext ctx) {
    List<Memory> memories = store.searchMemoriesByMessageFts(ctx.profileId(), ctx.ftsText(), ctx.limit());
    List<Memory> raw = store.searchRawHarvestMessages(ctx.profileId(), ctx.ftsText(), ctx.limit());
    if (raw.isEmpty()) {
      return RetrievalChannel.ranked(memories, type());
    }
    List<Memory> hits = new ArrayList<>();
    for (int i = 0; hits.size() < ctx.limit() && (i < raw.size() || i < memories.size()); i++) {
      if (i < raw.size()) hits.add(raw.get(i));
      if (i < memories.size() && hits.size() < ctx.limit()) hits.add(memories.get(i));
    }
    return RetrievalChannel.ranked(hits, type());
  }
}
