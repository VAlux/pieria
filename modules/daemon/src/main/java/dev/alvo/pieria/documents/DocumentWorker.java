package dev.alvo.pieria.documents;

import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.task.TaskRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Ingests queued documents one at a time, each as a task in the {@link TaskRegistry}, oldest first.
 * A run that ends wakes the worker for the next one, and so does every drop; the scheduler's poll
 * is the backstop.
 *
 * <p>A document is claimed by setting its task and moving it to {@code reading} before its task can
 * touch it, so the ingestor reads a row that already names its task and a claimed document is never
 * offered by {@link DocumentStore#nextQueued()} again.
 */
@Component
public class DocumentWorker {

  static final String TASK_KIND = "document";

  private static final Logger log = LoggerFactory.getLogger(DocumentWorker.class);

  private final DocumentStore documents;
  private final DocumentIngestor ingestor;
  private final TaskRegistry tasks;
  /** Runs the drains {@link #wake()} asks for, one after another, so none outlives {@link #shutdown()}. */
  private final ExecutorService waker =
    Executors.newSingleThreadExecutor(Thread.ofVirtual().name("document-worker").factory());

  private final Object lock = new Object();
  /** The document being ingested and its task; both null when idle. Guarded by {@link #lock}. */
  private String inFlight;
  private UUID inFlightTask;
  /** Documents that must not start, while they are being forgotten. Guarded by {@link #lock}. */
  private final Set<String> held = new HashSet<>();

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
      if (inFlight != null) {
        return false;
      }
      Document next = documents.nextQueued().orElse(null);
      if (next == null || held.contains(next.id())) {
        return false;
      }
      String documentId = next.id();
      String profileName = documents.profileName(next.profileId());
      CompletableFuture<Void> claimed = new CompletableFuture<>();
      inFlight = documentId;
      UUID taskId = null;
      try {
        taskId = tasks.submit(TASK_KIND, profileName, progress -> {
          try {
            claimed.join();
            return ingestor.run(documentId, progress);
          } finally {
            release(documentId);
            wake();
          }
        });
        inFlightTask = taskId;
        documents.update(next.withTask(taskId.toString()).withStatus(DocumentStatus.READING, null));
        claimed.complete(null);
      } catch (RuntimeException e) {
        claimed.completeExceptionally(e);
        if (taskId == null) {
          inFlight = null;
        }
        throw e;
      }
      log.info("document {}: ingest started as task {}", documentId, taskId);
      return true;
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
    synchronized (lock) {
      held.add(documentId);
      try {
        if (documentId.equals(inFlight)) {
          tasks.cancel(inFlightTask);
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        while (documentId.equals(inFlight)) {
          long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
          if (remaining <= 0) {
            throw new ConflictException("the document is still being read; try again shortly");
          }
          lock.wait(remaining);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        held.remove(documentId);
        throw new ConflictException("interrupted while stopping the document");
      } catch (RuntimeException e) {
        held.remove(documentId);
        throw e;
      }
    }
    try {
      action.run();
    } finally {
      synchronized (lock) {
        held.remove(documentId);
      }
    }
  }

  private void release(String documentId) {
    synchronized (lock) {
      if (documentId.equals(inFlight)) {
        inFlight = null;
        inFlightTask = null;
        lock.notifyAll();
      }
    }
  }
}
