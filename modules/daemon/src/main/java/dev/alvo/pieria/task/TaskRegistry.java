package dev.alvo.pieria.task;

import dev.alvo.pieria.audit.AuditRecorder;
import dev.alvo.pieria.audit.AuditRequestContext;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.model.ModelFailures;
import dev.alvo.pieria.model.ModelUnavailableException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * In-memory registry of async daemon tasks. {@link #submit} starts the work on a virtual thread and
 * returns immediately with a task id; the work reports progress through an
 * {@link TaskProgress} that atomically swaps the task's {@link TaskSnapshot}, which a
 * client reads (lock-free) via {@link #find} or {@link #all}. Terminal tasks are evicted after a
 * short TTL so the map stays bounded; progress is not persisted across daemon restarts.
 *
 * <p>{@link #cancel} requests cooperative, best-effort cancellation: the per-task cancel flag is
 * checked on the next progress tick (raising {@link TaskCancelledException}) and the worker thread
 * is interrupted as a backstop. The task stops at the next checkpoint or when an in-flight model
 * call returns; memories already stored before that point remain.
 */
@Component
public class TaskRegistry {

  private static final Logger log = LoggerFactory.getLogger(TaskRegistry.class);

  /**
   * How long a finished task remains readable before eviction.
   */
  private static final Duration TERMINAL_TTL = Duration.ofMinutes(10);

  private final Map<UUID, Entry> tasks = new ConcurrentHashMap<>();
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final AuditRecorder auditRecorder;

  /**
   * Test/standalone constructor: task execution works without profile audit persistence.
   */
  public TaskRegistry() {
    this.auditRecorder = null;
  }

  @org.springframework.beans.factory.annotation.Autowired
  public TaskRegistry(AuditRecorder auditRecorder) {
    this.auditRecorder = auditRecorder;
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
    return start(kind, profile, work, AuditRequestContext.current(), cancelledBeforeStart);
  }

  /**
   * Run a failed or cancelled task's work again as a new task with the same kind, profile and audit
   * origin. Only possible while the finished task is still held (see {@link #TERMINAL_TTL}); the
   * work is idempotent for every task kind the daemon submits (content-addressed ingest, code and
   * graph indexing).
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
    Function<TaskProgress, JsonNode> work = entry.work;
    if (work == null) {
      throw new ConflictException("This task's input is no longer held, so it cannot be retried");
    }
    log.info("task {} retried ({})", id, entry.kind);
    return start(entry.kind, entry.profile, work, entry.auditContext, () -> {});
  }

  private UUID start(String kind, String profile, Function<TaskProgress, JsonNode> work, AuditRequestContext origin,
                     Runnable cancelledBeforeStart) {
    UUID id = UUID.randomUUID();
    AtomicReference<TaskSnapshot> ref = new AtomicReference<>(TaskSnapshot.running(Instant.now()));
    Entry entry = new Entry(ref, kind, profile, origin, work, cancelledBeforeStart);
    tasks.put(id, entry);
    evictExpired();

    TaskProgress progress = new TaskProgress(id, ref, () -> entry.cancelRequested);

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
          entry.work = null;
          log.info("task {} succeeded ({})", id, kind);
        } else {
          log.info("task {} completed after cancellation ({})", id, kind);
        }
        auditTerminal(id, entry);
      } catch (TaskCancelledException e) {
        log.info("task {} cancelled", id);
        ref.updateAndGet(s -> s.cancelled(Instant.now()));
        auditTerminal(id, entry);
      } catch (ModelUnavailableException e) {
        // Classify and log the full cause chain: the bare wrapper message ("model extraction failed")
        // hid the real HTTP status / connection error that explains the failure.
        String reason = ModelFailures.describe(e);
        log.warn("task {} failed: model unavailable: {}", id, reason, e);
        ref.updateAndGet(s -> s.failed("model-unavailable", reason, Instant.now()));
        auditTerminal(id, entry);
      } catch (Throwable e) {
        // Catch Throwable, not just RuntimeException: the work runs via executor.submit(Runnable),
        // so any escaping Throwable (e.g. a GraalVM MissingReflectionRegistrationError from
        // serializing an unregistered result record) is otherwise captured silently in the unread
        // Future and the task is stranded RUNNING forever. A task boundary must always end terminal.
        // An interrupt backstop may surface as a wrapped interruption rather than our cancel signal.
        if (entry.cancelRequested) {
          log.info("task {} cancelled", id);
          ref.updateAndGet(s -> s.cancelled(Instant.now()));
        } else {
          log.warn("task {} failed", id, e);
          String message = e.getMessage() == null ? e.toString() : e.getMessage();
          ref.updateAndGet(s -> s.failed("failure", message, Instant.now()));
        }
        auditTerminal(id, entry);
      }
    };
    try {
      entry.future = executor.submit(run);
      if (entry.cancelRequested) {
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
    if (entry.ref.get().isTerminal()) {
      return CancelOutcome.ALREADY_TERMINAL;
    }
    entry.cancelRequested = true;
    if (entry.enteredOrAbandoned.compareAndSet(false, true)) {
      try {
        entry.cancelledBeforeStart.run();
      } catch (RuntimeException e) {
        log.warn("task {} cancellation cleanup failed", id, e);
      }
    }
    entry.ref.updateAndGet(snapshot -> snapshot.cancelled(Instant.now()));
    Future<?> future = entry.future;
    if (future != null) {
      future.cancel(true);
    }
    auditTerminal(id, entry);
    return CancelOutcome.CANCELLED;
  }

  private void evictExpired() {
    Instant cutoff = Instant.now().minus(TERMINAL_TTL);
    tasks.entrySet().removeIf(e -> {
      TaskSnapshot s = e.getValue().ref.get();
      return s.isTerminal() && s.finishedAt() != null && s.finishedAt().isBefore(cutoff);
    });
  }

  @PreDestroy
  public void shutdown() {
    executor.shutdownNow();
  }

  /**
   * Outcome of a {@link #cancel} request.
   */
  public enum CancelOutcome {CANCELLED, ALREADY_TERMINAL, NOT_FOUND}

  /**
   * Per-task bookkeeping: the live snapshot, the worker {@link Future} (for interrupt-on-cancel),
   * the immutable display metadata, and the cooperative cancel flag.
   */
  private static final class Entry {
    final AtomicReference<TaskSnapshot> ref;
    final String kind;
    final String profile;
    final AuditRequestContext auditContext;
    volatile Function<TaskProgress, JsonNode> work;
    final AtomicBoolean auditRecorded = new AtomicBoolean();
    final AtomicBoolean enteredOrAbandoned = new AtomicBoolean();
    final Runnable cancelledBeforeStart;
    volatile Future<?> future;
    volatile boolean cancelRequested;

    Entry(AtomicReference<TaskSnapshot> ref, String kind, String profile, AuditRequestContext auditContext,
          Function<TaskProgress, JsonNode> work, Runnable cancelledBeforeStart) {
      this.ref = ref;
      this.kind = kind;
      this.profile = profile;
      this.auditContext = auditContext;
      this.work = work;
      this.cancelledBeforeStart = cancelledBeforeStart;
    }

    TaskInfo info(UUID id) {
      TaskSnapshot snapshot = ref.get();
      boolean retryable = work != null && (snapshot.status() == TaskStatus.FAILED || snapshot.status() == TaskStatus.CANCELLED);
      return new TaskInfo(id, kind, profile, snapshot, retryable);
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
