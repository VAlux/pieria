package dev.alvo.pieria.importance;

import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.Timed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Periodically triggers {@link AssessmentWorker#drainOnce()}, and queues the memories stored before
 * assessment existed once at startup. Split from the worker so the draining logic stays testable
 * without a scheduler. Disabled in tests via {@code pieria.importance.scheduler-enabled=false}; the
 * run interval is {@code pieria.importance.poll-ms}.
 */
@Component
@ConditionalOnProperty(
  prefix = "pieria.importance",
  name = "scheduler-enabled",
  havingValue = "true",
  matchIfMissing = true)
public class AssessmentScheduler {

  private static final Logger log = LoggerFactory.getLogger(AssessmentScheduler.class);

  private final AssessmentWorker worker;
  private final MemoryStore store;

  public AssessmentScheduler(AssessmentWorker worker, MemoryStore store) {
    this.worker = worker;
    this.store = store;
  }

  @Scheduled(fixedDelayString = "${pieria.importance.poll-ms:5000}")
  public void drain() {
    long start = System.nanoTime();
    log.trace("importance assessment tick start");
    try {
      int assessed = worker.drainOnce();
      if (assessed > 0) {
        log.debug("importance assessment tick completed assessed={} totalMs={}", assessed, Timed.elapsedMillis(start));
      } else {
        log.trace("importance assessment tick completed assessed=0 totalMs={}", Timed.elapsedMillis(start));
      }
    } catch (RuntimeException e) {
      // Never let a batch failure kill the scheduler thread; the next tick retries the queued rows.
      log.warn("importance assessment tick failed", e);
    }
  }

  /** Queues every memory that has no assessment yet, so memories stored before this feature get one. */
  @EventListener(ApplicationReadyEvent.class)
  public void backfill() {
    try {
      int queued = store.backfillAssessmentQueue(Instant.now());
      log.info("importance assessment backfill queued {} memories", queued);
    } catch (RuntimeException e) {
      log.warn("importance assessment backfill failed", e);
    }
  }
}
