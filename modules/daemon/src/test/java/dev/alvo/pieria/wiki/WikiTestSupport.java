package dev.alvo.pieria.wiki;

import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.retrieval.DeterministicQueryAnalyzer;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.NoOpCodeIndexStore;

/** Builds the wiki stage from real collaborators for tests outside the wiki package. */
public final class WikiTestSupport {
  private WikiTestSupport() {}

  /** Retrieval settings an article's evidence recall can run with. */
  public static PieriaProperties.Retrieval retrieval() {
    return new PieriaProperties.Retrieval(true, 60, 3.0, 1.0, 1.0, 1.0, 0.5, 1.0, 2,
      20, 8, 10, 3000, 0.0, 0.0, 2, 20, 8, "heuristic", RecallMode.SYNTHESIZED, 0.60, 0.78,
      false, 0.4, true, 30, 400, 4000L, 1.0);
  }

  public static WikiStage stage(MemoryStore store, ModelGateway model, EffectiveConfigResolver config) {
    var retrieval = new RetrievalService(store, model, new DeterministicQueryAnalyzer(), new NoOpCodeIndexStore(),
      config, TraceProperties.defaults());
    return new WikiStage(store, new TopicCurator(store, model), new OutlineService(store, model, config),
      new WikiArticleWriter(store, model, config, new ArticleEvidence(store, retrieval)), config);
  }
}
