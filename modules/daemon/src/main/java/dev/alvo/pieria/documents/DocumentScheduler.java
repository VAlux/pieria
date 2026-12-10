package dev.alvo.pieria.documents;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Polls {@link DocumentWorker#drainOnce()} as a backstop to the worker waking itself, and at startup
 * puts documents a stop left {@code reading} or {@code ingesting} back in the queue; a requeued
 * document starts clean. Disabled in tests via {@code pieria.documents.scheduler-enabled=false}; the
 * poll interval is {@code pieria.documents.poll-ms}.
 */
@Component
@ConditionalOnProperty(
  prefix = "pieria.documents",
  name = "scheduler-enabled",
  havingValue = "true",
  matchIfMissing = true)
public class DocumentScheduler {

  private static final Logger log = LoggerFactory.getLogger(DocumentScheduler.class);

  private final DocumentWorker worker;
  private final DocumentStore documents;

  public DocumentScheduler(DocumentWorker worker, DocumentStore documents) {
    this.worker = worker;
    this.documents = documents;
  }

  @Scheduled(fixedDelayString = "${pieria.documents.poll-ms:2000}")
  public void drain() {
    try {
      worker.drainOnce();
    } catch (RuntimeException e) {
      // Never let a failure kill the scheduler thread; the next tick tries again.
      log.warn("document worker tick failed", e);
    }
  }

  @EventListener(ApplicationReadyEvent.class)
  public void requeue() {
    try {
      int requeued = documents.requeueInterrupted();
      if (requeued > 0) {
        log.info("requeued {} documents interrupted by a stop", requeued);
      }
    } catch (RuntimeException e) {
      log.warn("requeueing interrupted documents failed", e);
    }
    drain();
  }
}
