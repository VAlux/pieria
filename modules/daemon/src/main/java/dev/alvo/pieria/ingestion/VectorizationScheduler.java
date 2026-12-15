package dev.alvo.pieria.ingestion;

import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.tools.Timed;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Periodically triggers {@link VectorizationWorker#drainOnce()} on a thread of its own. Split from
 * the worker so the draining logic stays unit-testable without a scheduler. Disabled in tests via
 * {@code pieria.ingestion.vectorization-scheduler-enabled=false}; the run interval is configurable
 * through {@code pieria.ingestion.vectorization-interval-ms}.
 *
 * <p>It deliberately does not use {@code @Scheduled}: every {@code @Scheduled} job in the daemon
 * shares one thread, and the model-bound ones (importance assessment, clustering, wiki, sleep) hold
 * it for tens of seconds per call, which left the embedding queue one batch per minute or slower.
 */
@Component
@ConditionalOnProperty(
  prefix = "pieria.ingestion",
  name = "vectorization-scheduler-enabled",
  havingValue = "true",
  matchIfMissing = true)
public class VectorizationScheduler {

  private static final Logger log = LoggerFactory.getLogger(VectorizationScheduler.class);

  private final VectorizationWorker worker;
  private final long intervalMs;
  private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
    Thread.ofPlatform().daemon(true).name("vectorization").factory());

  public VectorizationScheduler(VectorizationWorker worker, PieriaProperties properties) {
    this.worker = worker;
    this.intervalMs = Math.max(1, properties.ingestion().vectorizationIntervalMs());
  }

  /**
   * Starts draining once the daemon is ready, as the {@code @Scheduled} trigger used to.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void start() {
    executor.scheduleWithFixedDelay(this::drain, 0, intervalMs, TimeUnit.MILLISECONDS);
  }

  @PreDestroy
  public void stop() {
    executor.shutdownNow();
  }

  /**
   * Drains batch after batch while they embed something, so a backlog is not held to one batch per
   * interval; a batch that embeds nothing (empty queue, provider down) ends the tick.
   */
  void drain() {
    long start = System.nanoTime();
    log.trace("vectorization drain tick start");
    try {
      int processed = 0;
      for (int batch = worker.drainOnce(); batch > 0 && !Thread.currentThread().isInterrupted();
           batch = worker.drainOnce()) {
        processed += batch;
      }
      if (processed > 0) {
        log.debug("vectorization drain tick completed processed={} totalMs={}",
          processed, Timed.elapsedMillis(start));
      } else {
        log.trace("vectorization drain tick completed processed=0 totalMs={}", Timed.elapsedMillis(start));
      }
    } catch (RuntimeException e) {
      // Never let a batch failure kill the scheduler thread; the next tick retries pending rows.
      log.warn("vectorization drain tick failed", e);
    }
  }
}
