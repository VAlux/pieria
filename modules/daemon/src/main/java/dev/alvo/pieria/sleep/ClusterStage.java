package dev.alvo.pieria.sleep;

import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.cluster.ClusterRepository;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Set;

/**
 * Starts a cluster run after a sleep, or joins the one already unfinished, and follows it for a
 * bounded time. The run itself belongs to the cluster worker: this stage only watches, and never
 * pauses or cancels it, not even when the sleep is cancelled.
 */
@Component
public class ClusterStage {
  static final String TRIGGER = "sleep";
  private static final String PHASE = "clusters";
  private static final Duration POLL = Duration.ofSeconds(2);
  private static final Set<String> TERMINAL = Set.of("completed", "completed_with_errors", "cancelled", "failed");
  /** States nothing advances by itself; waiting for them would only burn the follow window. */
  private static final Set<String> PARKED = Set.of("waiting", "paused");

  private final MemoryStore store;

  public ClusterStage(MemoryStore store) {
    this.store = store;
  }

  /**
   * Start (or join) the profile's cluster run and poll it until it finishes, parks, or
   * {@code followMinutes} elapse; {@code 0} reads the state once. Each poll ticks {@code lane}, which
   * is where a cancelled sleep stops following.
   *
   * @throws TaskCancelledException when {@code lane} reports cancellation
   */
  public SleepResult.Clusters startAndFollow(String profileId, int followMinutes, IngestProgressListener lane) {
    ClusterRepository.Run started = store.writeClusters(repo -> repo.startRun(profileId, TRIGGER));
    lane.onPhase(PHASE, 0, 1);
    long deadline = System.nanoTime() + Duration.ofMinutes(followMinutes).toNanos();
    ClusterRepository.Run current = started;
    while (true) {
      current = store.readClusters(repo -> repo.run(profileId, started.id())).orElse(current);
      if (TERMINAL.contains(current.state())) {
        lane.onPhase(PHASE, 1, 1);
        return new SleepResult.Clusters(current.id(), current.state(), false);
      }
      long remaining = deadline - System.nanoTime();
      if (PARKED.contains(current.state()) || remaining <= 0) {
        return new SleepResult.Clusters(current.id(), current.state(), true);
      }
      pause(Math.min(POLL.toNanos(), remaining));
      lane.onPhase(PHASE, 0, 1);
    }
  }

  private static void pause(long nanos) {
    try {
      Thread.sleep(Duration.ofNanos(nanos));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new TaskCancelledException();
    }
  }
}
