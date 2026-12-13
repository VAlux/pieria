package dev.alvo.pieria.config;

import dev.alvo.pieria.config.model.DaemonOverrides;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Sleep tuning: the background consolidation that weaves edgeless memories into the entity-relation
 * graph and, optionally, refreshes clusters afterwards.
 *
 * <p>{@code auto}, {@code budget}, {@code minIntervalHours}, {@code minNewMemories} and
 * {@code clusters} are per-profile tunable (see {@link DaemonOverrides.Sleep}); the rest is
 * process-global and deliberately absent from the overrides.
 *
 * <p>Graph extraction is batched, one model call per sub-batch of {@code graphBatchSize} memories
 * or {@code graphBatchCharBudget} characters, whichever closes first. {@code scanPageSize} bounds how
 * many orphans are fetched per page. Batches run concurrently, bounded by {@code parallelism}; the
 * effective concurrency is {@code min(parallelism, the small-slot provider's max concurrent calls)}.
 *
 * @param auto                 whether the scheduler sleeps this profile without being asked
 * @param budget               memories processed per automatic run
 * @param minIntervalHours     minimum hours between automatic sleeps of one profile
 * @param minNewMemories       new memories a profile needs before an automatic sleep
 * @param clusters             whether a sleep is followed by a cluster run
 * @param idleMinutes          minutes the daemon must be idle before an automatic sleep starts
 * @param pollMs               scheduler poll interval
 * @param graphBatchSize       memories per graph-extraction model call
 * @param graphBatchCharBudget max cumulative content characters per graph-extraction call
 * @param scanPageSize         orphans fetched from the store per page
 * @param parallelism          graph batches extracted concurrently
 * @param clusterFollowMinutes minutes to follow a cluster run started by a sleep
 */
@ConfigurationProperties(prefix = "pieria.sleep")
public record SleepProperties(
  @DefaultValue("true") boolean auto,
  @DefaultValue("500") int budget,
  @DefaultValue("20") int minIntervalHours,
  @DefaultValue("25") int minNewMemories,
  @DefaultValue("true") boolean clusters,
  @DefaultValue("15") int idleMinutes,
  @DefaultValue("300000") long pollMs,
  @DefaultValue("8") int graphBatchSize,
  @DefaultValue("6000") int graphBatchCharBudget,
  @DefaultValue("500") int scanPageSize,
  @DefaultValue("8") int parallelism,
  @DefaultValue("30") int clusterFollowMinutes) {

  public static final SleepProperties DEFAULT =
    new SleepProperties(true, 500, 20, 25, true, 15, 300_000L, 8, 6000, 500, 8, 30);

  public SleepProperties {
    budget = Math.max(1, budget);
    minIntervalHours = Math.max(0, minIntervalHours);
    minNewMemories = Math.max(0, minNewMemories);
    idleMinutes = Math.max(0, idleMinutes);
    pollMs = Math.max(1, pollMs);
    graphBatchSize = Math.max(1, graphBatchSize);
    graphBatchCharBudget = Math.max(1, graphBatchCharBudget);
    scanPageSize = Math.max(1, scanPageSize);
    parallelism = Math.max(1, parallelism);
    clusterFollowMinutes = Math.max(0, clusterFollowMinutes);
  }

  /** Memories processed per chunk of a sleep: one full fan-out of graph batches. */
  public int chunkSize() {
    return graphBatchSize * parallelism;
  }

  private static <T> T value(T override, T base) {
    return override == null ? base : override;
  }

  /** These properties with every non-null override applied; a null field inherits. */
  public SleepProperties overlay(DaemonOverrides.Sleep o) {
    if (o == null) {
      return this;
    }
    return new SleepProperties(value(o.auto(), auto), value(o.budget(), budget),
      value(o.minIntervalHours(), minIntervalHours), value(o.minNewMemories(), minNewMemories),
      value(o.clusters(), clusters), idleMinutes, pollMs, graphBatchSize, graphBatchCharBudget,
      scanPageSize, parallelism, clusterFollowMinutes);
  }

  /** The per-profile tunable subset, fully populated. */
  public DaemonOverrides.Sleep overrides() {
    return new DaemonOverrides.Sleep(auto, budget, minIntervalHours, minNewMemories, clusters);
  }
}
