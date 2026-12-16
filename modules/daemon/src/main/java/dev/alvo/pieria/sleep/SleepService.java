package dev.alvo.pieria.sleep;

import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.domain.sleep.SleepRun;
import dev.alvo.pieria.domain.sleep.SleepTrigger;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.model.ModelFailures;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.task.TaskLane;
import dev.alvo.pieria.task.TaskProgress;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs {@link SleepRunner} as a task, one sleep per profile at a time, and keeps the sleep history.
 * A manual request for a profile that is already sleeping is refused with the running task's id; the
 * scheduler's automatic request is told so instead of failing.
 *
 * <p>The task records its own run row: {@code running} when it starts, then {@code succeeded},
 * {@code cancelled} or {@code failed}. Cancellation and a lost provider reach the closure as
 * exceptions and are rethrown after the run is closed, so the task registry still classifies the
 * task itself.
 *
 * <p>The task's work claims the profile again when it starts, because the registry's retry runs the
 * same work as a new task: a retry holds the profile like any other sleep, or fails without touching
 * anything while another sleep holds it.
 */
@Service
public class SleepService {
  private static final String STAGE_GRAPH = "graph";
  private static final String STAGE_CONTRADICTIONS = "contradictions";
  private static final String STAGE_CLUSTERS = "clusters";
  private static final String STAGE_WIKI = "wiki";

  /** The profile's sleep as seen by the status endpoint and the scheduler. */
  public record Status(long neverSlept, long neverSleptCounted, SleepProperties settings, SleepRun lastRun,
                       boolean due, String notDueReason) {
  }

  /** A profile's running sleep; held from the claim until the task's closure leaves. */
  private static final class Claim {
    final CompletableFuture<UUID> taskId = new CompletableFuture<>();
    /** Set once the closure runs; a task cancelled before that never releases its claim itself. */
    final AtomicBoolean entered = new AtomicBoolean();

    /** The claim a task's work takes itself as it starts, when {@link #start} made none for it. */
    static Claim entered(UUID taskId) {
      Claim claim = new Claim();
      claim.taskId.complete(taskId);
      claim.entered.set(true);
      return claim;
    }
  }

  private final MemoryStore store;
  private final TaskRegistry tasks;
  private final SleepRunner runner;
  private final ModelGateway model;
  private final EffectiveConfigResolver config;
  private final SleepActivityTracker activity;
  private final ObjectMapper mapper;
  private final ConcurrentHashMap<String, Claim> running = new ConcurrentHashMap<>();

  public SleepService(MemoryStore store, TaskRegistry tasks, SleepRunner runner, ModelGateway model,
                      EffectiveConfigResolver config, SleepActivityTracker activity, ObjectMapper mapper) {
    this.store = store;
    this.tasks = tasks;
    this.runner = runner;
    this.model = model;
    this.config = config;
    this.activity = activity;
    this.mapper = mapper;
  }

  /**
   * Start a sleep of {@code profileName}'s never-slept memories, the newest {@code limit} of them
   * (null for all).
   *
   * @throws SleepAlreadyRunningException a {@link SleepTrigger#MANUAL} call while the profile sleeps
   * @throws NotFoundException            the profile does not exist
   */
  public SleepStart start(String profileName, SleepTrigger trigger, Integer limit) {
    if (limit != null && limit < 1) {
      throw new IllegalArgumentException("limit must be at least 1");
    }
    Profile profile = profile(profileName);
    AtomicBoolean claimed = new AtomicBoolean();
    Claim claim = running.compute(profile.id(), (_, current) -> {
      if (current != null && !stale(current)) {
        return current;
      }
      Claim fresh = new Claim();
      fresh.taskId.complete(tasks.submit("sleep", profileName,
        progress -> sleep(profile, trigger, limit, progress)));
      claimed.set(true);
      return fresh;
    });
    UUID taskId = claim.taskId.join();
    if (claimed.get()) {
      return new SleepStart(taskId, false);
    }
    if (trigger == SleepTrigger.MANUAL) {
      throw new SleepAlreadyRunningException(taskId);
    }
    return new SleepStart(taskId, true);
  }

  /** Whether a sleep of the profile is running right now. */
  public boolean isRunning(String profileId) {
    Claim claim = running.get(profileId);
    return claim != null && !stale(claim);
  }

  public Status status(String profileName) {
    Profile profile = profile(profileName);
    String id = profile.id();
    SleepProperties settings = config.resolve(id).sleep();
    long counted = store.countUnslept(id, true);
    SleepGate.Due due = SleepGate.due(settings, Instant.now(), store.lastCompletedSleep(id).orElse(null), counted,
      isRunning(id));
    return new Status(store.countUnslept(id, false), counted, settings,
      store.sleepRuns(id, 1).stream().findFirst().orElse(null), due.due(), due.reason());
  }

  /** The profile's sleep history, newest first. */
  public List<SleepRun> runs(String profileName, int limit) {
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be at least 1");
    }
    return store.sleepRuns(profile(profileName).id(), limit);
  }

  private Profile profile(String name) {
    return store.findProfile(name).orElseThrow(() -> NotFoundException.profile(name));
  }

  /**
   * A claim whose task was cancelled before its closure ran: nothing will release it. A task that
   * did start releases its own claim, even when cancelled, so it is never stale.
   */
  private boolean stale(Claim claim) {
    UUID id = claim.taskId.getNow(null);
    return id != null && !claim.entered.get()
      && tasks.find(id).map(snapshot -> snapshot.status() != TaskStatus.RUNNING).orElse(true);
  }

  private JsonNode sleep(Profile profile, SleepTrigger trigger, Integer limit, TaskProgress progress) {
    Claim claim = enter(profile.id(), progress.taskId());
    try {
      if (!model.isExtractionModelUsable()) {
        throw ModelUnavailableException.extractionModelUnusable(model.extractionModelName(), "nothing was slept");
      }
      return runSleep(profile, trigger, limit, progress.taskId(), progress);
    } finally {
      running.remove(profile.id(), claim);
    }
  }

  /**
   * Claims the profile for the task {@code taskId} as its work starts. A first run finds the claim
   * {@link #start} made for it. A retried run, or one whose claim was taken over as stale, finds none
   * of its own and takes the profile unless another live sleep holds it.
   *
   * @throws SleepAlreadyRunningException another sleep holds the profile; nothing was written
   */
  private Claim enter(String profileId, UUID taskId) {
    Claim holder = running.compute(profileId, (_, current) -> {
      if (current != null && taskId.equals(current.taskId.getNow(null))) {
        current.entered.set(true);
        return current;
      }
      return current != null && !stale(current) ? current : Claim.entered(taskId);
    });
    UUID holderTask = holder.taskId.join();
    if (!taskId.equals(holderTask)) {
      throw new SleepAlreadyRunningException(holderTask);
    }
    return holder;
  }

  private JsonNode runSleep(Profile profile, SleepTrigger trigger, Integer limit, UUID taskId, TaskProgress progress) {
    String profileId = profile.id();
    boolean clusters = config.resolve(profileId).sleep().clusters();
    boolean wiki = config.resolve(profileId).wiki().enabled();
    String runId = UUID.randomUUID().toString();
    Instant sleptAt = Instant.now();
    long before = store.countUnslept(profileId, false);
    store.insertSleepRun(new SleepRun(runId, profileId, trigger, taskId.toString(), sleptAt, null, "running", limit,
      0, false, stages(clusters, wiki), null, null));

    TaskLane graph = progress.lane(STAGE_GRAPH);
    TaskLane contradictions = progress.lane(STAGE_CONTRADICTIONS);
    TaskLane clusterLane = clusters ? progress.lane(STAGE_CLUSTERS) : null;
    TaskLane wikiLane = wiki ? progress.lane(STAGE_WIKI) : null;
    try {
      graph.start();
      contradictions.start();
      SleepResult result = runner.run(profileId, runId, trigger, sleptAt, limit,
        () -> activity.lastActivity().isAfter(sleptAt),
        new SleepRunner.Lanes(graph, contradictions, orNoop(clusterLane), orNoop(wikiLane)));
      graph.complete();
      contradictions.complete();
      if (clusterLane != null) {
        clusterLane.complete();
      }
      if (wikiLane != null) {
        wikiLane.complete();
      }
      JsonNode tree = mapper.valueToTree(result);
      String json = mapper.writeValueAsString(result);
      uninterrupted(() -> store.finishSleepRun(runId, "succeeded", Instant.now(), result.memoriesSlept(),
        result.wokeEarly(), json, null));
      return tree;
    } catch (TaskCancelledException e) {
      abandon(runId, profileId, before, "cancelled", "cancelled");
      throw e;
    } catch (RuntimeException e) {
      // The registry reads an interrupt as a cancel too, whatever the wrapper it surfaced as.
      boolean cancelled = Thread.currentThread().isInterrupted();
      abandon(runId, profileId, before, cancelled ? "cancelled" : "failed",
        cancelled ? "cancelled" : ModelFailures.forUser(e));
      throw e;
    }
  }

  private static List<String> stages(boolean clusters, boolean wiki) {
    List<String> stages = new ArrayList<>(List.of(STAGE_GRAPH, STAGE_CONTRADICTIONS));
    if (clusters) {
      stages.add(STAGE_CLUSTERS);
    }
    if (wiki) {
      stages.add(STAGE_WIKI);
    }
    return List.copyOf(stages);
  }

  private static IngestProgressListener orNoop(TaskLane lane) {
    return lane == null ? IngestProgressListener.noop() : lane;
  }

  /**
   * Closes a run that stopped early. The runner leaves every finished chunk stamped, so the count is
   * read as the drop in never-slept memories since the run began; ingest during the run can only make
   * it an underestimate.
   */
  private void abandon(String runId, String profileId, long before, String state, String error) {
    uninterrupted(() -> {
      long slept = Math.max(0, before - store.countUnslept(profileId, false));
      store.finishSleepRun(runId, state, Instant.now(), (int) Math.min(Integer.MAX_VALUE, slept), false, null, error);
    });
  }

  /** Runs store work that a cancel's interrupt would otherwise fail inside the connection pool. */
  private static void uninterrupted(Runnable work) {
    boolean interrupted = Thread.interrupted();
    try {
      work.run();
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
