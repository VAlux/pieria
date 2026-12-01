package dev.alvo.pieria.sleep;

import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.domain.profile.ProfileCount;
import dev.alvo.pieria.domain.sleep.SleepTrigger;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * Starts an automatic sleep when a profile is due and the daemon is idle. One tick starts at most one
 * sleep, for the due profile with the most memories that still cost a model call, so sleeps never
 * overlap and the busiest profile goes first.
 */
@Component
public class SleepScheduler {
  private static final Logger log = LoggerFactory.getLogger(SleepScheduler.class);
  private static final String SLEEP_KIND = "sleep";

  private final MemoryStore store;
  private final TaskRegistry tasks;
  private final SleepService sleeps;
  private final ModelGateway model;
  private final EffectiveConfigResolver config;
  private final SleepActivityTracker activity;
  private final SleepProperties settings;

  public SleepScheduler(MemoryStore store, TaskRegistry tasks, SleepService sleeps, ModelGateway model,
                        EffectiveConfigResolver config, SleepActivityTracker activity, SleepProperties settings) {
    this.store = store;
    this.tasks = tasks;
    this.sleeps = sleeps;
    this.model = model;
    this.config = config;
    this.activity = activity;
    this.settings = settings;
  }

  @Scheduled(fixedDelayString = "${pieria.sleep.poll-ms:300000}", initialDelayString = "${pieria.sleep.poll-ms:300000}")
  public void tick() {
    try {
      start();
    } catch (RuntimeException e) {
      // A bad tick must not stop the schedule.
      log.warn("sleep: automatic sleep check failed", e);
    }
  }

  /** A sleep left running by a previous process is closed as interrupted; its memories are still unslept, so the profile stays due. */
  @EventListener(ApplicationReadyEvent.class)
  public void recover() {
    int interrupted = store.interruptRunningSleepRuns(Instant.now());
    if (interrupted > 0) {
      log.info("sleep: marked {} unfinished runs as interrupted", interrupted);
    }
  }

  private void start() {
    List<TaskRegistry.TaskInfo> running = tasks.all().stream()
      .filter(task -> task.snapshot().status() == TaskStatus.RUNNING).toList();
    if (running.stream().anyMatch(task -> SLEEP_KIND.equals(task.kind()))) {
      return;
    }
    boolean otherWorkRunning = !running.isEmpty();
    Instant now = Instant.now();
    if (!SleepGate.idle(now, activity.lastActivity(), settings.idleMinutes(), otherWorkRunning)) {
      return;
    }
    Profile chosen = null;
    SleepProperties chosenSettings = null;
    long most = -1;
    for (ProfileCount entry : store.listProfiles()) {
      Profile profile = entry.profile();
      SleepProperties profileSettings = config.resolve(profile.id()).sleep();
      long counted = store.countUnslept(profile.id(), true);
      boolean due = SleepGate.due(profileSettings, now, store.lastCompletedSleep(profile.id()).orElse(null), counted,
        sleeps.isRunning(profile.id())).due();
      if (due && counted > most) {
        chosen = profile;
        chosenSettings = profileSettings;
        most = counted;
      }
    }
    if (chosen == null) {
      return;
    }
    // Last, so neither a busy daemon nor one with nothing due probes the provider on every tick. The
    // gateway logs why the model is unusable (once per change), so this skip can stay quiet.
    if (!model.isExtractionModelUsable()) {
      log.debug("sleep: {} is due, but the extraction model is not usable; skipping this tick", chosen.name());
      return;
    }
    log.info("sleep: starting an automatic sleep of {} ({} new memories)", chosen.name(), most);
    sleeps.start(chosen.name(), SleepTrigger.AUTO, chosenSettings.budget());
  }
}
