package dev.alvo.pieria.task;

import dev.alvo.pieria.audit.AuditRecorder;
import dev.alvo.pieria.audit.AuditRequestContext;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.model.ModelFailures;
import dev.alvo.pieria.model.ModelUnavailableException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * In-memory registry of async daemon tasks. {@link #submit} starts the work on a virtual thread and
 * returns immediately with a task id; the work reports progress through an
 * {@link TaskProgress} that atomically swaps the task's {@link TaskSnapshot}, which a
 * client reads (lock-free) via {@link #find} or {@link #all}. Failed attempts stay visible longer
 * for recovery. Task inputs and progress are kept in memory for this daemon process.
 *
 * <p>Cancellation and the ingest watchdog mark the task terminal and interrupt its worker. The
 * worker checks that state at its next progress tick (raising {@link TaskCancelledException}).
 * Memories already stored before that point remain.
 */
@Component
public class TaskRegistry {

  private static final Logger log = LoggerFactory.getLogger(TaskRegistry.class);

  private static final Duration TERMINAL_TTL = Duration.ofMinutes(10);
  private static final Duration FAILURE_TTL = Duration.ofDays(1);
  private static final String DEFAULT_INGEST_IDLE_TIMEOUT = "PT15M";
  private static final String STALLED = "task-stalled";

  private final Map<UUID, Entry> tasks = new ConcurrentHashMap<>();
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(
    Thread.ofPlatform().daemon(true).name("task-watchdog").factory());
  private final AuditRecorder auditRecorder;
  private final Duration ingestIdleTimeout;

  /**
   * Test/standalone constructor: task execution works without profile audit persistence.
   */
  public TaskRegistry() {
    this(null);
  }

  public TaskRegistry(AuditRecorder auditRecorder) {
    this(auditRecorder, DEFAULT_INGEST_IDLE_TIMEOUT);
  }

  @Autowired
  public TaskRegistry(AuditRecorder auditRecorder,
                      @Value("${pieria.tasks.ingest-idle-timeout:" + DEFAULT_INGEST_IDLE_TIMEOUT + "}") String ingestIdleTimeout) {
    this.auditRecorder = auditRecorder;
    this.ingestIdleTimeout = Duration.parse(ingestIdleTimeout);
    if (this.ingestIdleTimeout.isNegative() || this.ingestIdleTimeout.isZero()) {
      throw new IllegalArgumentException("pieria.tasks.ingest-idle-timeout must be positive");
    }
  }

  /**
   * Register and start a task tagged with {@code kind} (e.g. {@code "ingest"}, {@code "code"}, or a
   * caller-supplied label) and {@code profile}. {@code work} receives a named-lane progress owner and
   * returns the terminal result payload. A {@link TaskCancelledException} is recorded as
   * {@code CANCELLED}; a {@link ModelUnavailableException} as {@code model-unavailable}; any other
   * failure as {@code failure}.
   */
  public UUID submit(String kind, String profile, Function<TaskProgress, JsonNode> work) {
    return submit(kind, profile, work, () -> {});
  }

  /** Releases any external reservation if cancellation prevents the original task from entering its work. */
  public UUID submit(String kind, String profile, Function<TaskProgress, JsonNode> work, Runnable cancelledBeforeStart) {
    return start(kind, profile, work, AuditRequestContext.current(), cancelledBeforeStart, true, false);
  }

  /** Async transcript and message ingests have a deadline between progress updates. */
  public UUID submitIngest(String kind, String profile, Function<TaskProgress, JsonNode> work) {
    return start(kind, profile, work, AuditRequestContext.current(), () -> {}, true, true);
  }

  /** For work whose owning service manages retries through its own queue. */
  public UUID submitOnce(String kind, String profile, Function<TaskProgress, JsonNode> work) {
    return start(kind, profile, work, AuditRequestContext.current(), () -> {}, false, false);
  }

  /**
   * Run a failed or cancelled task's work again as a new task with the same kind, profile and audit
   * origin. Each attempt can be retried once while its input is held. If the new attempt fails,
   * that attempt can be retried in turn.
   *
   * @throws NotFoundException  when the task is unknown or already evicted
   * @throws ConflictException when the task is still running or succeeded
   */
  public UUID retry(UUID id) {
    evictExpired();
    Entry entry = tasks.get(id);
    if (entry == null) {
      throw NotFoundException.task(id.toString());
    }
    TaskStatus status = entry.ref.get().status();
    if (status != TaskStatus.FAILED && status != TaskStatus.CANCELLED) {
      throw new ConflictException("Only failed or cancelled tasks can be retried; this one is " + status.name().toLowerCase(Locale.ROOT));
    }
    return retry(id, entry).orElseThrow(() -> new ConflictException("Retry is unavailable for this attempt"));
  }

  /** Retry the failed attempts shown to the caller, skipping entries that are no longer eligible. */
  public int retryFailed(List<UUID> ids) {
    evictExpired();
    int retried = 0;
    for (UUID id : ids) {
      Entry entry = id == null ? null : tasks.get(id);
      if (entry != null && entry.ref.get().status() == TaskStatus.FAILED && retry(id, entry).isPresent()) {
        retried++;
      }
    }
    return retried;
  }

  private Optional<UUID> retry(UUID id, Entry entry) {
    if (!entry.retryable(entry.ref.get())) {
      return Optional.empty();
    }
    Function<TaskProgress, JsonNode> work = entry.retryWork.getAndSet(null);
    if (work == null) {
      return Optional.empty();
    }
    try {
      UUID retryId = start(entry.kind, entry.profile, work, entry.auditContext, () -> {}, true, entry.watchIdle);
      log.info("task {} retried as {} ({})", id, retryId, entry.kind);
      return Optional.of(retryId);
    } catch (RuntimeException e) {
      entry.retryWork.set(work);
      throw e;
    }
  }

  private UUID start(String kind, String profile, Function<TaskProgress, JsonNode> work, AuditRequestContext origin,
                     Runnable cancelledBeforeStart, boolean retryable, boolean watchIdle) {
    UUID id = UUID.randomUUID();
    AtomicReference<TaskSnapshot> ref = new AtomicReference<>(TaskSnapshot.running(Instant.now()));
    Entry entry = new Entry(ref, kind, profile, origin, retryable ? work : null, cancelledBeforeStart, watchIdle);
    tasks.put(id, entry);

    TaskProgress progress = new TaskProgress(id, ref);

    Runnable run = () -> {
      if (!entry.enteredOrAbandoned.compareAndSet(false, true)) {
        return;
      }
      // Tasks the work submits itself (e.g. onboarding's graph pass) inherit this task's origin,
      // so their completion is audited under the same profile request.
      try (AuditRequestContext.Scope ignored = AuditRequestContext.bind(origin)) {
        JsonNode result = work.apply(progress);
        ref.updateAndGet(s -> s.succeeded(result, Instant.now()));
        if (ref.get().status() == TaskStatus.SUCCEEDED) {
          // Only failed or cancelled tasks can be retried; let a finished one's input be collected.
          entry.retryWork.set(null);
          log.info("task {} succeeded ({})", id, kind);
        } else {
          log.info("task {} returned after being stopped ({})", id, kind);
        }
      } catch (TaskCancelledException e) {
        if (!ref.getAndUpdate(s -> s.cancelled(Instant.now())).isTerminal()) {
          log.info("task {} cancelled", id);
        }
      } catch (ModelUnavailableException e) {
        // Classify and log the full cause chain: the bare wrapper message ("model extraction failed")
        // hid the real HTTP status / connection error that explains the failure.
        String reason = ModelFailures.describe(e);
        if (!ref.getAndUpdate(s -> s.failed("model-unavailable", reason, Instant.now())).isTerminal()) {
          log.warn("task {} failed: model unavailable: {}", id, reason, e);
        }
      } catch (Throwable e) {
        // Catch Throwable, not just RuntimeException: the work runs via executor.submit(Runnable),
        // so any escaping Throwable (e.g. a GraalVM MissingReflectionRegistrationError from
        // serializing an unregistered result record) is otherwise captured silently in the unread
        // Future and the task is stranded RUNNING forever. A task boundary must always end terminal.
        String message = e.getMessage() == null ? e.toString() : e.getMessage();
        if (!ref.getAndUpdate(s -> s.failed("failure", message, Instant.now())).isTerminal()) {
          log.warn("task {} failed", id, e);
        }
      } finally {
        entry.workerStopped = true;
        auditTerminal(id, entry);
      }
    };
    try {
      entry.future = executor.submit(run);
      if (entry.stopRequested) {
        entry.future.cancel(true);
      }
    } catch (RuntimeException e) {
      tasks.remove(id, entry);
      throw e;
    }

    return id;
  }

  private void auditTerminal(UUID id, Entry entry) {
    if (auditRecorder == null || entry.auditContext == null || !entry.auditRecorded.compareAndSet(false, true)) {
      return;
    }
    TaskSnapshot snapshot = entry.ref.get();
    auditRecorder.recordTaskTerminal(entry.auditContext, id.toString(), entry.kind,
      snapshot.startedAt(), snapshot.finishedAt(), snapshot.status().name(), snapshot.result(),
      snapshot.errorKind(), snapshot.errorMessage());
  }

  /**
   * The current snapshot for {@code id}, or empty if unknown or already evicted.
   */
  public Optional<TaskSnapshot> find(UUID id) {
    evictExpired();
    Entry entry = tasks.get(id);
    return Optional.ofNullable(entry).map(e -> e.ref.get());
  }

  /**
   * The full {@link TaskInfo} (display metadata plus snapshot) for {@code id}, or empty if unknown
   * or already evicted.
   */
  public Optional<TaskInfo> findInfo(UUID id) {
    evictExpired();
    Entry entry = tasks.get(id);
    return Optional.ofNullable(entry).map(e -> e.info(id));
  }

  /**
   * All known tasks (running and recently-finished within the TTL window), newest first.
   */
  public List<TaskInfo> all() {
    evictExpired();
    List<TaskInfo> infos = new ArrayList<>(tasks.size());
    tasks.forEach((id, entry) -> infos.add(entry.info(id)));
    infos.sort(Comparator.comparing((TaskInfo i) -> i.snapshot().startedAt()).reversed());
    return infos;
  }

  /**
   * Request cooperative cancellation of {@code id}. Returns {@code NOT_FOUND} when unknown,
   * {@code ALREADY_TERMINAL} when the task has already finished, or {@code CANCELLED} when a running
   * task was signalled to stop.
   */
  public CancelOutcome cancel(UUID id) {
    evictExpired();
    Entry entry = tasks.get(id);
    if (entry == null) {
      return CancelOutcome.NOT_FOUND;
    }
    if (entry.ref.getAndUpdate(snapshot -> snapshot.cancelled(Instant.now())).isTerminal()) {
      return CancelOutcome.ALREADY_TERMINAL;
    }
    stop(id, entry);
    return CancelOutcome.CANCELLED;
  }

  private void stop(UUID id, Entry entry) {
    entry.stopRequested = true;
    if (entry.enteredOrAbandoned.compareAndSet(false, true)) {
      try {
        entry.cancelledBeforeStart.run();
      } catch (RuntimeException e) {
        log.warn("task {} cancellation cleanup failed", id, e);
      } finally {
        entry.workerStopped = true;
      }
    }
    Future<?> future = entry.future;
    if (future != null) {
      future.cancel(true);
    }
    auditTerminal(id, entry);
  }

  @PostConstruct
  void startSweeper() {
    // Other daemon schedulers run inference, so their scheduler can itself be blocked by an outage.
    long interval = Math.clamp(ingestIdleTimeout.toMillis(), 1, 30_000);
    sweeper.scheduleWithFixedDelay(() -> {
      try {
        sweep();
      } catch (RuntimeException e) {
        log.warn("task cleanup failed", e);
      }
    }, interval, interval, TimeUnit.MILLISECONDS);
  }

  private void sweep() {
    Instant now = Instant.now();
    Instant cutoff = now.minus(ingestIdleTimeout);
    long idleMillis = ingestIdleTimeout.toMillis();
    String idle = idleMillis >= 60_000 && idleMillis % 60_000 == 0 ? ingestIdleTimeout.toMinutes() + " min"
      : idleMillis / 1000.0 + " s";
    tasks.forEach((id, entry) -> {
      TaskSnapshot snapshot = entry.ref.get();
      if (!entry.watchIdle || snapshot.isTerminal() || snapshot.lastProgressAt().isAfter(cutoff)) {
        return;
      }
      String stage = snapshot.lanes().stream().filter(lane -> !lane.state().terminal())
        .map(lane -> lane.phase() == null ? lane.name() : lane.phase() + " (" + lane.done() + "/" + lane.total() + ")")
        .findFirst().orElse("startup");
      String reason = "No progress for " + idle + " while at " + stage + ".";
      if (entry.ref.compareAndSet(snapshot, snapshot.failed(STALLED, reason, now))) {
        log.warn("task {} failed ({}): {}", id, entry.kind, reason);
        stop(id, entry);
      }
    });
    evictExpired();
  }

  private void evictExpired() {
    Instant now = Instant.now();
    tasks.entrySet().removeIf(e -> {
      TaskSnapshot s = e.getValue().ref.get();
      Duration ttl = s.status() == TaskStatus.FAILED ? FAILURE_TTL : TERMINAL_TTL;
      return s.isTerminal() && s.finishedAt().isBefore(now.minus(ttl));
    });
  }

  @PreDestroy
  public void shutdown() {
    sweeper.shutdownNow();
    executor.shutdownNow();
  }

  /**
   * Outcome of a {@link #cancel} request.
   */
  public enum CancelOutcome {CANCELLED, ALREADY_TERMINAL, NOT_FOUND}

  /**
   * Per-task bookkeeping: the live snapshot, the worker {@link Future} (for interrupt-on-cancel),
   * the immutable display metadata, and the remaining retry input.
   */
  private static final class Entry {
    final AtomicReference<TaskSnapshot> ref;
    final String kind;
    final String profile;
    final AuditRequestContext auditContext;
    final AtomicReference<Function<TaskProgress, JsonNode>> retryWork;
    final AtomicBoolean auditRecorded = new AtomicBoolean();
    final AtomicBoolean enteredOrAbandoned = new AtomicBoolean();
    final Runnable cancelledBeforeStart;
    final boolean watchIdle;
    volatile Future<?> future;
    volatile boolean stopRequested;
    volatile boolean workerStopped;

    Entry(AtomicReference<TaskSnapshot> ref, String kind, String profile, AuditRequestContext auditContext,
          Function<TaskProgress, JsonNode> retryWork, Runnable cancelledBeforeStart, boolean watchIdle) {
      this.ref = ref;
      this.kind = kind;
      this.profile = profile;
      this.auditContext = auditContext;
      this.retryWork = new AtomicReference<>(retryWork);
      this.cancelledBeforeStart = cancelledBeforeStart;
      this.watchIdle = watchIdle;
    }

    TaskInfo info(UUID id) {
      TaskSnapshot snapshot = ref.get();
      return new TaskInfo(id, kind, profile, snapshot, retryable(snapshot));
    }

    boolean retryable(TaskSnapshot snapshot) {
      // A stopped ingest can still be finishing a chunk. Let that worker leave before replaying it.
      boolean stopping = watchIdle && (snapshot.status() == TaskStatus.CANCELLED || STALLED.equals(snapshot.errorKind()));
      return retryWork.get() != null
        && (snapshot.status() == TaskStatus.FAILED || snapshot.status() == TaskStatus.CANCELLED)
        && (!stopping || workerStopped);
    }
  }

  /**
   * Immutable view of a task for listing: its id, display metadata, current snapshot, and whether
   * {@link #retry} would accept it.
   */
  public record TaskInfo(UUID id, String kind, String profile, TaskSnapshot snapshot, boolean retryable) {

    public TaskInfo(UUID id, String kind, String profile, TaskSnapshot snapshot) {
      this(id, kind, profile, snapshot, false);
    }
  }
}
