package dev.alvo.pieria.config;

import dev.alvo.pieria.config.model.DaemonOverrides;
import dev.alvo.pieria.config.toml.ConfigCodec;
import dev.alvo.pieria.storage.MemoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves the effective per-profile configuration: the global Spring-bound
 * {@link PieriaProperties} overlaid with the profile's persisted overrides
 * ({@code profile_config} row, pushed via {@code PUT /v1/profiles/{name}/config}).
 *
 * <p>Resolutions are cached by profile id; the config controller invalidates on every write
 * (single-writer daemon, so invalidation is exact). Resolution is fail-open: a missing row,
 * unparseable JSON, or a store that does not support profile config all yield the global config —
 * configuration must never break recall or ingest.
 */
@Component
public class EffectiveConfigResolver {

  private static final Logger log = LoggerFactory.getLogger(EffectiveConfigResolver.class);

  private final PieriaProperties properties;
  private final MemoryStore store;
  private final WikiProperties wiki;
  private final SleepProperties sleep;
  private final ImportanceProperties importance;
  private final ConcurrentHashMap<String, ResolvedConfig> cache = new ConcurrentHashMap<>();

  @Autowired
  public EffectiveConfigResolver(PieriaProperties properties, MemoryStore store, WikiProperties wiki,
                                 SleepProperties sleep, ImportanceProperties importance) {
    this.wiki = wiki;
    this.sleep = sleep;
    this.importance = importance;
    this.properties = properties;
    this.store = store;
  }

  public EffectiveConfigResolver(PieriaProperties properties, MemoryStore store, WikiProperties wiki,
                                 SleepProperties sleep) {
    this(properties,store,wiki,sleep,ImportanceProperties.DEFAULT);
  }

  public EffectiveConfigResolver(PieriaProperties properties, MemoryStore store, WikiProperties wiki) {
    this(properties,store,wiki,SleepProperties.DEFAULT,ImportanceProperties.DEFAULT);
  }

  public EffectiveConfigResolver(PieriaProperties properties, MemoryStore store) {
    this(properties,store,WikiProperties.DEFAULT,SleepProperties.DEFAULT,ImportanceProperties.DEFAULT);
  }

  /**
   * Global-only resolver for tests and the eval harness: never consults a store, every profile
   * resolves to the global configuration.
   */
  public static EffectiveConfigResolver withoutOverrides(PieriaProperties properties) {
    return new EffectiveConfigResolver(properties, null);
  }

  /**
   * Field-by-field overlay: a null override inherits the global value. The process-global
   * ingestion fields (outbox batching/retries, vectorization scheduler, near-duplicate threshold —
   * the store reads that one once at construction) are never overridden.
   */
  private static ResolvedConfig overlay(ResolvedConfig global, DaemonOverrides overrides) {
    return new ResolvedConfig(
      overlayIngestion(global.ingestion(), overrides.ingestion()),
      overlayRetrieval(global.retrieval(), overrides.retrieval()), global.wiki().overlay(overrides.wiki()),
      global.sleep().overlay(overrides.sleep()), global.importance().overlay(overrides.importance()),
      overrides.usage() != null && Boolean.TRUE.equals(overrides.usage().enabled()));
  }

  private static PieriaProperties.Ingestion overlayIngestion(PieriaProperties.Ingestion g,
                                                             DaemonOverrides.Ingestion o) {
    if (o == null) {
      return g;
    }
    return new PieriaProperties.Ingestion(
      nvl(o.chunkSizeChars(), g.chunkSizeChars()),
      nvl(o.chunkOverlapMessages(), g.chunkOverlapMessages()),
      nvl(o.maxExtractionConcurrency(), g.maxExtractionConcurrency()),
      g.verifyMode(),
      g.extractionSamples(),
      nvl(o.interrogativeQueriesPerMemory(), g.interrogativeQueriesPerMemory()),
      nvl(o.maxExtractedCandidatesPerChunk(), g.maxExtractedCandidatesPerChunk()),
      nvl(o.graphFromExtraction(), g.graphFromExtraction()),
      g.maxGraphEntitiesPerMemory(),
      g.maxGraphTriplesPerMemory(),
      g.outboxBatchSize(),
      g.outboxMaxAttempts(),
      g.vectorizationSchedulerEnabled(),
      g.vectorizationIntervalMs(),
      g.chunkLedgerEnabled(),
      g.nearDuplicateThreshold());
  }

  private static PieriaProperties.Retrieval overlayRetrieval(PieriaProperties.Retrieval g,
                                                             DaemonOverrides.Retrieval o) {
    if (o == null) {
      return g;
    }
    return new PieriaProperties.Retrieval(
      nvl(o.vectorEnabled(), g.vectorEnabled()),
      nvl(o.rrfK(), g.rrfK()),
      nvl(o.weightExactKey(), g.weightExactKey()),
      nvl(o.weightFtsMemory(), g.weightFtsMemory()),
      nvl(o.weightHydeVector(), g.weightHydeVector()),
      nvl(o.weightDirectVector(), g.weightDirectVector()),
      nvl(o.weightFtsMessage(), g.weightFtsMessage()),
      nvl(o.weightGraph(), g.weightGraph()),
      nvl(o.graphDepth(), g.graphDepth()),
      nvl(o.graphFanout(), g.graphFanout()),
      nvl(o.graphSeedLimit(), g.graphSeedLimit()),
      nvl(o.channelLimit(), g.channelLimit()),
      nvl(o.channelTimeoutMs(), g.channelTimeoutMs()),
      nvl(o.weightSymbolFts(), g.weightSymbolFts()),
      nvl(o.weightCodeGraph(), g.weightCodeGraph()),
      nvl(o.codeGraphDepth(), g.codeGraphDepth()),
      nvl(o.codeGraphFanout(), g.codeGraphFanout()),
      nvl(o.codeGraphSeedLimit(), g.codeGraphSeedLimit()),
      nvl(o.codeGraphMinConfidence(), g.codeGraphMinConfidence()),
      nvl(o.recallMode(), g.recallMode()),
      nvl(o.nearDuplicateThreshold(), g.nearDuplicateThreshold()),
      nvl(o.semanticDuplicateThreshold(), g.semanticDuplicateThreshold()),
      nvl(o.rerankEnabled(), g.rerankEnabled()),
      nvl(o.rerankSemanticWeight(), g.rerankSemanticWeight()),
      nvl(o.rerankModelEnabled(), g.rerankModelEnabled()),
      nvl(o.rerankWindow(), g.rerankWindow()),
      nvl(o.rerankSnippetChars(), g.rerankSnippetChars()),
      nvl(o.rerankTimeoutMs(), g.rerankTimeoutMs()),
      nvl(o.harvestedWeight(), g.harvestedWeight()));
  }

  private static <T> T nvl(T override, T global) {
    return override != null ? override : global;
  }

  /**
   * The effective configuration for the given profile id (cached).
   */
  public ResolvedConfig resolve(String profileId) {
    return cache.computeIfAbsent(profileId, this::load);
  }

  /**
   * The global configuration with no per-profile overrides applied.
   */
  public ResolvedConfig global() {
    return new ResolvedConfig(properties.ingestion(), properties.retrieval(), wiki, sleep, importance, false);
  }

  /**
   * Drop the cached resolution for a profile; the next {@link #resolve} re-reads the store.
   */
  public void invalidate(String profileId) {
    cache.remove(profileId);
  }

  private ResolvedConfig load(String profileId) {
    ResolvedConfig global = new ResolvedConfig(properties.ingestion(), properties.retrieval(), wiki, sleep, importance, false);
    if (store == null) {
      return global;
    }
    try {
      return store.getProfileConfig(profileId)
        .map(json -> overlay(global, ConfigCodec.bind(ConfigCodec.parseJson(json), DaemonOverrides.class)))
        .orElse(global);
    } catch (RuntimeException e) {
      log.warn("could not resolve per-profile config for {} ({}); using global config", profileId, e.toString());
      return global;
    }
  }
}
