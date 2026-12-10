package dev.alvo.pieria.documents;

import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.task.TaskProgress;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskStatus;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * Ingests queued documents one at a time, each as a task in the {@link TaskRegistry}, oldest first.
 * A run that ends wakes the worker for the next one, and so does every drop; the scheduler's poll
 * is the backstop.
 *
 * <p>A document is claimed by setting its task and moving it to {@code reading} before its task can
 * touch it, so the ingestor reads a row that already names its task and a claimed document is never
 * offered by {@link DocumentStore#nextQueued()} again.
 *
 * <p>A run is let go by its task body when the body ends, or by the worker when the task ended
 * (cancelled) before its body ever ran, which a task cancelled while still waiting to start does.
 * Exactly one of the two takes the run, so the body of a run the worker let go never starts.
 *
 * <p>A cancelled run marks its document failed, so the person can retry it and a restart does not
 * quietly undo the cancel; a run stopped because its document or profile is being removed does not,
 * since the row is about to go.
 *
 * <p>A run that ends with anything else escaping the ingestor (an {@link Error} such as running out
 * of memory or a native-image registration error, or an unexpected exception) marks its document
 * failed with the generic message when the ingestor had not already recorded a failure, so it can
 * be retried and is not re-read at every start.
 */
@Component
public class DocumentWorker {

  static final String TASK_KIND = "document";
  static final String CANCELLED_MESSAGE = "cancelled — retry to read it again";

  private static final Logger log = LoggerFactory.getLogger(DocumentWorker.class);

  /** One claimed document and its task; {@code taken} goes to whichever of the body and the worker lets it go first. */
  private static final class Run {
    final String documentId;
    final String profileId;
    final AtomicBoolean taken = new AtomicBoolean();
    UUID taskId;

    Run(String documentId, String profileId) {
      this.documentId = documentId;
      this.profileId = profileId;
    }
  }

  private final DocumentStore documents;
  private final DocumentIngestor ingestor;
  private final TaskRegistry tasks;
  /** Runs the drains {@link #wake()} asks for, one after another, so none outlives {@link #shutdown()}. */
  private final ExecutorService waker =
    Executors.newSingleThreadExecutor(Thread.ofVirtual().name("document-worker").factory());

  private final Object lock = new Object();
  /** The run in flight, or null when idle. Guarded by {@link #lock}. */
  private Run inFlight;
  /** Documents being forgotten, once per caller. Guarded by {@link #lock}. */
  private final List<String> heldDocuments = new ArrayList<>();
  /** Profiles being deleted, once per caller. Guarded by {@link #lock}. */
  private final List<String> heldProfiles = new ArrayList<>();

  public DocumentWorker(DocumentStore documents, DocumentIngestor ingestor, TaskRegistry tasks) {
    this.documents = documents;
    this.ingestor = ingestor;
    this.tasks = tasks;
  }

  /**
   * Starts the oldest queued document, unless one is already in flight.
   *
   * @return true when a document was started
   */
  public boolean drainOnce() {
    synchronized (lock) {
      letGoIfNeverStarted();
      if (inFlight != null) {
        return false;
      }
      Document next = documents.nextQueued().orElse(null);
      if (next == null || isHeld(next.id(), next.profileId())) {
        return false;
      }
      Run run = new Run(next.id(), next.profileId());
      String profileName = documents.profileName(next.profileId());
      CompletableFuture<Void> claimed = new CompletableFuture<>();
      inFlight = run;
      try {
        run.taskId = tasks.submitOnce(TASK_KIND, profileName, progress -> body(run, claimed, progress));
        documents.update(next.withTask(run.taskId.toString()).withStatus(DocumentStatus.READING, null));
        claimed.complete(null);
      } catch (RuntimeException e) {
        claimed.completeExceptionally(e);
        if (run.taskId == null) {
          inFlight = null;
        }
        throw e;
      }
      log.info("document {}: ingest started as task {}", run.documentId, run.taskId);
      return true;
    }
  }

  private JsonNode body(Run run, CompletableFuture<Void> claimed, TaskProgress progress) {
    if (!run.taken.compareAndSet(false, true)) {
      // The worker let this run go: its task had ended before the body started.
      throw new TaskCancelledException();
    }
    try {
      claimed.join();
      return ingestor.run(run.documentId, progress);
    } catch (TaskCancelledException e) {
      markCancelled(run);
      throw e;
    } catch (RuntimeException | Error e) {
      markFailed(run, e);
      throw e;
    } finally {
      release(run);
      wake();
    }
  }

  /** Drains on the worker's own thread, so a drop returns at once. Does nothing once shut down. */
  public void wake() {
    try {
      waker.execute(() -> {
        try {
          drainOnce();
        } catch (RuntimeException e) {
          log.warn("document worker drain failed", e);
        }
      });
    } catch (RejectedExecutionException e) {
      log.debug("document worker is shut down; not draining");
    }
  }

  /** Stops taking wake-ups and lets a drain already asked for finish, before the stores close. */
  @PreDestroy
  public void shutdown() throws InterruptedException {
    waker.shutdown();
    if (!waker.awaitTermination(10, TimeUnit.SECONDS)) {
      log.warn("document worker did not stop within 10 seconds");
    }
  }

  /**
   * Runs {@code action} while the document can't be started: a running ingest of it is cancelled and
   * awaited first, and the document is held until the action returns.
   *
   * @throws ConflictException when the running ingest has not stopped within {@code timeout}
   */
  public void whileStopped(String documentId, Duration timeout, Runnable action) {
    whileHeld(heldDocuments, documentId, run -> run.documentId.equals(documentId), timeout,
      "the document is still being read; try again shortly", action);
  }

  /**
   * Runs {@code action} while no document of the profile can be started: a running ingest of one of
   * them is cancelled and awaited first.
   *
   * @throws ConflictException when the running ingest has not stopped within {@code timeout}
   */
  public void whileStoppedProfile(String profileId, Duration timeout, Runnable action) {
    whileHeld(heldProfiles, profileId, run -> run.profileId.equals(profileId), timeout,
      "a document of this profile is still being read; try again shortly", action);
  }

  private void whileHeld(List<String> held, String key, Predicate<Run> affected, Duration timeout, String busy,
                         Runnable action) {
    synchronized (lock) {
      held.add(key);
      try {
        if (inFlight != null && affected.test(inFlight)) {
          tasks.cancel(inFlight.taskId);
          letGoIfNeverStarted();
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        while (inFlight != null && affected.test(inFlight)) {
          long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
          if (remaining <= 0) {
            throw new ConflictException(busy);
          }
          lock.wait(remaining);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        held.remove(key);
        throw new ConflictException(busy);
      } catch (RuntimeException e) {
        held.remove(key);
        throw e;
      }
    }
    try {
      action.run();
    } finally {
      synchronized (lock) {
        held.remove(key);
      }
    }
  }

  /**
   * Lets the in-flight run go when its task has ended but its body never started, as with a task
   * cancelled before it ran; nothing else would ever release it. Called with {@link #lock} held.
   */
  private void letGoIfNeverStarted() {
    Run run = inFlight;
    if (run == null || run.taskId == null) {
      return;
    }
    boolean ended = tasks.find(run.taskId).map(snapshot -> snapshot.status() != TaskStatus.RUNNING).orElse(true);
    if (ended && run.taken.compareAndSet(false, true)) {
      log.info("document {}: task {} ended before it started", run.documentId, run.taskId);
      markCancelled(run);
      inFlight = null;
      lock.notifyAll();
    }
  }

  /** Marks a cancelled run's document failed, unless it is being forgotten or its profile deleted. */
  private void markCancelled(Run run) {
    synchronized (lock) {
      if (isHeld(run.documentId, run.profileId)) {
        return;
      }
      try {
        documents.findById(run.documentId).ifPresent(document -> documents.update(
          document.withStatus(DocumentStatus.FAILED, CANCELLED_MESSAGE)
            .withResult(document.memoryCount(), Instant.now())));
      } catch (RuntimeException e) {
        log.warn("document {}: could not record the cancel", run.documentId, e);
      }
    }
  }

  /**
   * Marks a run's document failed after {@code failure} escaped the ingestor, unless it is being
   * forgotten or its profile deleted, or it already ended (the ingestor records the failures it
   * knows, such as a model outage, before rethrowing them).
   */
  private void markFailed(Run run, Throwable failure) {
    log.warn("document {}: ingest ended abnormally", run.documentId, failure);
    synchronized (lock) {
      if (isHeld(run.documentId, run.profileId)) {
        return;
      }
      try {
        documents.findById(run.documentId)
          .filter(document -> document.status() == DocumentStatus.READING || document.status() == DocumentStatus.INGESTING)
          .ifPresent(document -> documents.update(
            document.withStatus(DocumentStatus.FAILED, DocumentIngestor.UNREADABLE_MESSAGE)
              .withResult(document.memoryCount(), Instant.now())));
      } catch (RuntimeException e) {
        log.warn("document {}: could not record the failure", run.documentId, e);
      }
    }
  }

  private boolean isHeld(String documentId, String profileId) {
    return heldDocuments.contains(documentId) || heldProfiles.contains(profileId);
  }

  private void release(Run run) {
    synchronized (lock) {
      if (inFlight == run) {
        inFlight = null;
        lock.notifyAll();
      }
    }
  }
}
