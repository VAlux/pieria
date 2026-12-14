package dev.alvo.pieria.importance;

import dev.alvo.pieria.api.response.ReassessResult;
import dev.alvo.pieria.config.ProfileConfigChanged;
import dev.alvo.pieria.config.model.DaemonOverrides;
import dev.alvo.pieria.domain.error.NoFallbackException;
import dev.alvo.pieria.domain.error.ReassessRunningException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.importance.AssessmentCounts;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.model.slots.ModelSlots;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.task.TaskLane;
import dev.alvo.pieria.task.TaskProgress;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Assessment progress of a space and its sub-spaces, the Re-assess action, and the re-queue that
 * follows a change of a space's own priorities note.
 *
 * <p>Re-assess runs as a task, at most one per space. It queues the space and its descendants for a
 * fresh assessment and reports progress until the background worker has drained the queue. Cancelling
 * it takes the memories it re-queued, those that already have an assessment, off the queue again.
 * A global note change applies from the next daemon start and needs a Re-assess to reach memories
 * already assessed; only a space's own note triggers the automatic re-queue.
 */
@Service
public class AssessmentService {

  private static final Logger log = LoggerFactory.getLogger(AssessmentService.class);
  private static final String KIND = "assessment";
  private static final Duration POLL = Duration.ofSeconds(1);
  /** How long the queue may stand still, with the model unusable, before the task gives up. */
  private static final Duration MODEL_LOSS_WINDOW = Duration.ofSeconds(60);

  /** A space's assessment progress; {@code runningTaskId} is null when no re-assess runs. */
  public record Status(long queued, long failed, long assessable, Instant lastAssessedAt, UUID runningTaskId) {
  }

  /** The outcome of asking for a re-assess. */
  public record ReassessStart(UUID taskId, boolean alreadyRunning, int requeued) {
  }

  /**
   * A space's re-assess, held from its start until its work has left, clean-up included. The registry
   * reports a cancelled task at once, while its clean-up is still to come, so the claim, not the task
   * status, says whether a re-assess is in progress.
   */
  private static final class Claim {
    volatile UUID taskId;
    /** The role the re-assess judges with; null when the slot chooses. */
    final SlotRole use;
    /** Set once the task's work runs; a task cancelled before that never releases its claim itself. */
    final AtomicBoolean entered = new AtomicBoolean();

    Claim(SlotRole use) {
      this.use = use;
    }
  }

  private final MemoryStore store;
  private final TaskRegistry tasks;
  private final ModelGateway model;
  private final ObjectMapper mapper;
  private final ModelSlots slots;
  private final ConcurrentHashMap<String, Claim> running = new ConcurrentHashMap<>();

  public AssessmentService(MemoryStore store, TaskRegistry tasks, ModelGateway model, ObjectMapper mapper,
                           ModelSlots slots) {
    this.slots = slots;
    this.store = store;
    this.tasks = tasks;
    this.model = model;
    this.mapper = mapper;
  }

  /**
   * Counts over the space and its descendants.
   *
   * @throws NotFoundException the space does not exist
   */
  public Status status(String profileName) {
    String profileId = profileId(profileName);
    AssessmentCounts counts = store.assessmentCounts(store.profileSubtree(profileId));
    return new Status(counts.queued(), counts.failed(), counts.assessable(), counts.lastAssessedAt(),
      runningTask(profileId));
  }

  /**
   * Starts a re-assess of the space and its descendants, or returns the one already running when it
   * judges with the same {@code use}. With {@code use} set, the small slot's member of that role judges
   * every memory it re-queues and never falls over to the other.
   *
   * @param use the role to judge with, or null to let the slot choose
   * @throws NotFoundException   the space does not exist
   * @throws NoFallbackException {@code use} is the fallback and the small slot has none
   * @throws ReassessRunningException a re-assess with another {@code use} is already running
   */
  public ReassessStart reassess(String profileName, SlotRole use) {
    String profileId = profileId(profileName);
    if (use == SlotRole.FALLBACK && slots.snapshot(Slot.SMALL).fallback() == null) {
      throw new NoFallbackException(Slot.SMALL.wire());
    }
    CompletableFuture<Integer> queued = new CompletableFuture<>();
    boolean[] started = {false};
    Claim claim = running.compute(profileId, (_, current) -> {
      if (current != null && !stale(current)) {
        return current;
      }
      Claim fresh = new Claim(use);
      started[0] = true;
      fresh.taskId = tasks.submit(KIND, profileName, progress -> reassess(profileId, progress, queued, fresh, use));
      return fresh;
    });
    UUID taskId = claim.taskId;
    if (!started[0]) {
      if (claim.use != use) {
        throw new ReassessRunningException(claim.use == null ? null : claim.use.wire());
      }
      return new ReassessStart(taskId, true, 0);
    }
    // The task re-queues as it starts; a task that fails or is cancelled first never does.
    return new ReassessStart(taskId, false, queued.completeOnTimeout(0, 5, TimeUnit.SECONDS).join());
  }

  /** Re-queues the space and its descendants when the space's own priorities note changed. */
  @EventListener
  public void onConfigChanged(ProfileConfigChanged event) {
    if (note(event.before()).equals(note(event.after()))) {
      return;
    }
    int requeued = store.requeueAssessments(store.profileSubtree(event.profileId()), Instant.now(), null);
    log.info("importance priorities of {} changed; {} memories queued for assessment", event.profileId(), requeued);
  }

  private static String note(DaemonOverrides overrides) {
    if (overrides == null || overrides.importance() == null || overrides.importance().priorities() == null) {
      return "";
    }
    return overrides.importance().priorities().strip();
  }

  private JsonNode reassess(String profileId, TaskProgress progress, CompletableFuture<Integer> queued,
                            Claim claim, SlotRole use) {
    claim.entered.set(true);
    try {
      return reassess(profileId, progress, queued, store.profileSubtree(profileId), use);
    } finally {
      queued.complete(0);
      running.remove(profileId, claim);
    }
  }

  private JsonNode reassess(String profileId, TaskProgress progress, CompletableFuture<Integer> queued,
                            List<String> subtree, SlotRole use) {
    if (!model.isExtractionModelUsable()) {
      throw ModelUnavailableException.extractionModelUnusable(model.extractionModelName(), "nothing was re-queued");
    }
    TaskLane lane = progress.lane(KIND);
    try {
      int requeued = store.requeueAssessments(subtree, Instant.now(), use);
      queued.complete(requeued);
      long lastRemaining = -1;
      Instant lastChange = Instant.now();
      while (true) {
        int remaining = (int) store.assessmentCounts(subtree).queued();
        lane.onPhase(KIND, Math.max(0, requeued - remaining), requeued);
        if (remaining == 0) {
          lane.complete();
          return mapper.valueToTree(new ReassessResult(requeued, 0, false));
        }
        Instant now = Instant.now();
        if (remaining != lastRemaining) {
          lastRemaining = remaining;
          lastChange = now;
        } else if (Duration.between(lastChange, now).compareTo(MODEL_LOSS_WINDOW) >= 0
          && !model.isExtractionModelUsable()) {
          throw ModelUnavailableException.extractionModelUnusable(model.extractionModelName(),
            "the queued memories stay queued for the background worker");
        }
        pause(progress);
      }
    } catch (RuntimeException e) {
      // A cancel interrupts the thread, which can surface as a store failure instead of a cancellation.
      if (cancelled(progress)) {
        Thread.interrupted();
        int removed = store.unqueueAssessed(subtree);
        log.info("re-assess of {} cancelled; {} re-queued memories taken off the queue", profileId, removed);
      }
      throw e;
    }
  }

  private static boolean cancelled(TaskProgress progress) {
    try {
      progress.checkCancelled();
      return false;
    } catch (TaskCancelledException e) {
      return true;
    }
  }

  private static void pause(TaskProgress progress) {
    try {
      Thread.sleep(POLL);
    } catch (InterruptedException e) {
      throw new TaskCancelledException();
    }
    progress.checkCancelled();
  }

  private boolean isRunning(UUID taskId) {
    return tasks.find(taskId).map(snapshot -> snapshot.status() == TaskStatus.RUNNING).orElse(false);
  }

  /** A claim whose task ended before its work ran: nothing will release it. */
  private boolean stale(Claim claim) {
    return !claim.entered.get() && !isRunning(claim.taskId);
  }

  private UUID runningTask(String profileId) {
    Claim claim = running.get(profileId);
    return claim != null && !stale(claim) ? claim.taskId : null;
  }

  private String profileId(String profileName) {
    return store.findProfile(profileName).orElseThrow(() -> NotFoundException.profile(profileName)).id();
  }
}
