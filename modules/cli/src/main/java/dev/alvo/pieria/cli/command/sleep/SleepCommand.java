package dev.alvo.pieria.cli.command.sleep;

import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.api.response.SleepRunResponse;
import dev.alvo.pieria.api.response.SleepStartResponse;
import dev.alvo.pieria.api.response.SleepStatusResponse;
import dev.alvo.pieria.api.response.TaskStatusResponse;
import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.log.ProgressReporter;
import dev.alvo.pieria.cli.modules.daemon.DaemonUrls;
import dev.alvo.pieria.cli.modules.task.TaskPoller;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.client.HealthClient;
import dev.alvo.pieria.client.SleepClient;
import dev.alvo.pieria.client.TaskClient;
import dev.alvo.pieria.client.exception.DaemonClientException;
import dev.alvo.pieria.client.exception.DaemonHttpException;
import dev.alvo.pieria.client.exception.DaemonUnavailableException;
import dev.alvo.pieria.mapping.ProfileResolver;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * {@code pieria sleep} — consolidate a profile's memories that have never slept: weave them into the
 * entity-relation graph, check them against older facts for contradictions, and refresh the clusters.
 *
 * <p>The run is a background task on the daemon (model-heavy); this command starts it, or follows the
 * one already running, and prints the outcome. {@code --dry-run} only reads the profile's sleep
 * status (no model call): what a run would cover, whether an automatic sleep is due and if not why,
 * and the last run.
 */
@Command(
  name = "sleep",
  description = "Consolidate memories that have never slept: graph, contradictions and clusters",
  mixinStandardHelpOptions = true
)
public final class SleepCommand implements Callable<Integer> {

  private static final ObjectMapper MAPPER = JsonMapper.builder()
    .configure(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, false)
    .build();

  private final Logger log = new Logger();

  @Option(names = "--project-dir", description = "Project directory used to auto-derive the profile (default: current directory).")
  Path projectDir = Path.of("");

  @Option(names = "--profile", description = "Explicit profile slug; omit to auto-derive per directory.")
  String profile;

  @Option(names = "--daemon-url", description = "Daemon base URL (default: $PIERIA_DAEMON_URL or http://127.0.0.1:8077).")
  String daemonUrl;

  @Option(names = "--limit", paramLabel = "<n>", description = "Sleep at most this many memories in this run.")
  Integer limit;

  @Option(names = "--dry-run", description = "Report how many memories a run would cover and whether an automatic sleep is due,"
    + " without sleeping anything.")
  boolean dryRun;

  @Override
  public Integer call() {
    Path dir = projectDir.toAbsolutePath().normalize();
    String resolvedProfile = resolveProfile(dir);
    String url = DaemonUrls.resolve(daemonUrl);

    if (!new HealthClient(url, BuildInfo.clientIdentity()).reachable()) {
      return daemonDown(url);
    }
    return dryRun ? dryRun(url, resolvedProfile) : run(url, resolvedProfile);
  }

  private int dryRun(String url, String profile) {
    try {
      SleepStatusResponse status = new SleepClient(url, BuildInfo.clientIdentity()).status(profile);
      long never = status.neverSlept();
      long covered = limit == null ? never : Math.min(never, limit);
      log.info("Profile '{}' has {} {} that never slept; a run would cover {}.",
        profile, never, memories(never), covered);
      if (status.due()) {
        log.info("Automatic sleep: due.");
      } else {
        log.info("Automatic sleep: not due ({}).", status.notDueReason());
      }
      SleepRunResponse last = status.lastRun();
      if (last != null) {
        log.info("Last sleep: {} ({}, {} memories).", last.startedAt(), last.state(), last.memoriesSlept());
      }
      return 0;
    } catch (DaemonUnavailableException e) {
      return daemonDown(url);
    } catch (DaemonClientException e) {
      log.error("Could not read sleep status for '{}': {}", profile, e.getMessage());
      return 1;
    }
  }

  /** Start (or join) the sleep task, poll it, and map the outcome to an exit code. */
  private int run(String url, String profile) {
    ProgressReporter reporter = new ProgressReporter();
    try {
      SleepStartResponse started = new SleepClient(url, BuildInfo.clientIdentity()).start(profile, limit);
      if (started.alreadyRunning()) {
        log.info("A sleep is already running for '{}'; following it…", profile);
      } else {
        log.info("Sleeping profile '{}'…", profile);
      }
      TaskStatusResponse task = new TaskPoller(new TaskClient(url, BuildInfo.clientIdentity()))
        .await(started.taskId(), reporter);
      reporter.finish();
      if ("SUCCEEDED".equals(task.status())) {
        report(task.result());
        return 0;
      }
      if ("model-unavailable".equals(task.errorKind())) {
        log.error("The daemon is up but the model provider is unreachable or does not serve the extraction model,"
          + " so nothing was slept.");
        if (task.errorMessage() != null && !task.errorMessage().isBlank()) {
          log.error("Reason: {}", task.errorMessage());
        } else {
          log.error("Start your model provider (e.g. Ollama), make sure the extraction model is available,"
            + " and re-run 'pieria sleep'.");
        }
        return 4;
      }
      log.error("Sleep failed: {}", task.errorMessage() == null ? "sleep task " + task.status().toLowerCase() : task.errorMessage());
      return 1;
    } catch (DaemonUnavailableException e) {
      reporter.finish();
      return daemonDown(url);
    } catch (DaemonHttpException e) {
      reporter.finish();
      if (e.status() == 503) {
        log.error("The daemon is up but the model provider is unreachable, so nothing was slept.");
        if (e.daemonMessage() != null && !e.daemonMessage().isBlank()) {
          log.error("Reason: {}", e.daemonMessage());
        }
        return 4;
      }
      log.error("Sleep failed (HTTP {}): {}", e.status(), e.body());
      return 1;
    } catch (DaemonClientException e) {
      reporter.finish();
      log.error("Sleep failed: {}", e.getMessage());
      return 1;
    }
  }

  /** Terminal "done" line from the {@link SleepResult} JSON. */
  private void report(JsonNode resultNode) {
    SleepResult result = resultNode == null ? null : MAPPER.treeToValue(resultNode, SleepResult.class);
    if (result == null || result.memoriesSlept() == 0) {
      log.info("Done. Nothing to sleep.");
      return;
    }
    int adopted = result.graph() == null ? 0 : result.graph().adopted();
    int resolved = result.contradictions() == null ? 0
      : result.contradictions().replaced() + result.contradictions().corrected();
    String clusters = result.clusters() == null || result.clusters().state() == null
      ? "skipped" : result.clusters().state();
    log.info("Done. Slept {} {}: {} linked into the graph, {} contradiction(s) resolved, clusters {}.",
      result.memoriesSlept(), memories(result.memoriesSlept()), adopted, resolved, clusters);
  }

  private static String memories(long count) {
    return count == 1 ? "memory" : "memories";
  }

  private int daemonDown(String url) {
    log.error("Pieria daemon is not reachable at {}.", url);
    log.error("Start it with 'docker compose up -d' and re-run 'pieria sleep'.");
    return 3;
  }

  private String resolveProfile(Path dir) {
    if (profile != null && !profile.isBlank()) {
      return ProfileResolver.normalize(profile);
    }
    return ProfileResolver.create(dir).resolve();
  }
}
