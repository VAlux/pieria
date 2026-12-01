package dev.alvo.pieria.sleep;

import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.sleep.SleepTrigger;
import dev.alvo.pieria.graph.GraphAdoptionResult;
import dev.alvo.pieria.graph.GraphAdoptionService;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * One sleep: takes the profile's never-slept memories, newest first, and settles them in chunks. A
 * chunk is one full fan-out of graph batches; its graph adoption and contradiction check run to the
 * end, and only then are its memories stamped. A run that is cancelled, loses its model provider or
 * wakes early therefore leaves every finished chunk stamped and every other memory untouched, and
 * the next run resumes from there.
 *
 * <p>The lanes' ticks carry progress across the whole selection and are the cancellation
 * checkpoints: a lane throws to stop the run. Synchronous and free of task plumbing, so the task
 * registry, the scheduler and the REST endpoint all call {@link #run}.
 */
@Service
public class SleepRunner {
  private static final String PHASE_GRAPH = "graph";
  private static final String PHASE_CONTRADICTIONS = "contradictions";

  /** Where each stage reports progress; each doubles as that stage's cancellation checkpoint. */
  public record Lanes(IngestProgressListener graph, IngestProgressListener contradictions,
                      IngestProgressListener clusters) {
    public static Lanes noop() {
      IngestProgressListener noop = IngestProgressListener.noop();
      return new Lanes(noop, noop, noop);
    }
  }

  private final MemoryStore store;
  private final GraphAdoptionService graph;
  private final ContradictionStage contradictions;
  private final ClusterStage clusters;
  private final EffectiveConfigResolver config;

  public SleepRunner(MemoryStore store, GraphAdoptionService graph, ContradictionStage contradictions,
                     ClusterStage clusters, EffectiveConfigResolver config) {
    this.store = store;
    this.graph = graph;
    this.contradictions = contradictions;
    this.clusters = clusters;
    this.config = config;
  }

  /**
   * Sleep {@code profileId}'s never-slept memories, stamping each with {@code sleptAt} and
   * {@code runId} once its chunk is done.
   *
   * @param limit the newest this many never-slept memories; null means all of them
   * @param wake  polled at every chunk boundary of an {@link SleepTrigger#AUTO} run, never of a
   *              manual one; true ends the run early with the finished chunks kept
   */
  public SleepResult run(String profileId, String runId, SleepTrigger trigger, Instant sleptAt, Integer limit,
                         BooleanSupplier wake, Lanes lanes) {
    SleepProperties sleep = config.resolve(profileId).sleep();
    List<Memory> selection = store.findUnslept(profileId, limit == null ? Integer.MAX_VALUE : limit);
    int total = selection.size();
    int chunkSize = sleep.chunkSize();

    GraphAdoptionResult adopted = GraphAdoptionResult.EMPTY;
    int checked = 0;
    int replaced = 0;
    int corrected = 0;
    int slept = 0;
    boolean wokeEarly = false;
    for (int start = 0; start < total; start += chunkSize) {
      if (trigger == SleepTrigger.AUTO && wake.getAsBoolean()) {
        wokeEarly = true;
        break;
      }
      List<Memory> chunk = selection.subList(start, Math.min(total, start + chunkSize));
      adopted = adopted.plus(graph.adopt(profileId, chunk, offset(lanes.graph(), PHASE_GRAPH, start, total)));
      lanes.graph().onPhase(PHASE_GRAPH, start + chunk.size(), total);
      SleepResult.Contradictions found = contradictions.check(profileId, chunk,
        offset(lanes.contradictions(), PHASE_CONTRADICTIONS, start, total));
      lanes.contradictions().onPhase(PHASE_CONTRADICTIONS, start + chunk.size(), total);
      checked += found.checked();
      replaced += found.replaced();
      corrected += found.corrected();
      // A memory forgotten while its chunk ran is not stamped, so count what was.
      slept += store.stampSlept(profileId, ids(chunk), sleptAt, runId);
    }

    SleepResult.Clusters followed = SleepResult.Clusters.SKIPPED;
    if (!wokeEarly && slept > 0 && sleep.clusters()) {
      followed = clusters.startAndFollow(profileId, sleep.clusterFollowMinutes(), lanes.clusters());
    }
    return new SleepResult(runId, trigger.wire(), sleptAt, slept, store.countUnslept(profileId, false), wokeEarly,
      new SleepResult.Graph(adopted.memoriesScanned(), adopted.memoriesAdopted(), adopted.entitiesAdded(),
        adopted.edgesAdded()),
      new SleepResult.Contradictions(checked, replaced, corrected), followed);
  }

  /**
   * A stage reports progress within its own chunk; the lane wants it across the whole selection.
   * Ticks of any other phase are dropped.
   */
  private static IngestProgressListener offset(IngestProgressListener lane, String phase, int chunkStart, int total) {
    return (reported, done, ignored) -> {
      if (phase.equals(reported)) {
        lane.onPhase(phase, chunkStart + done, total);
      }
    };
  }

  private static List<String> ids(List<Memory> chunk) {
    List<String> ids = new ArrayList<>(chunk.size());
    for (Memory memory : chunk) {
      ids.add(memory.id());
    }
    return ids;
  }
}
