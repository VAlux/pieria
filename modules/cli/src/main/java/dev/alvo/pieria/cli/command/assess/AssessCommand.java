package dev.alvo.pieria.cli.command.assess;

import dev.alvo.pieria.api.response.AssessmentStatusResponse;
import dev.alvo.pieria.api.response.ReassessResponse;
import dev.alvo.pieria.api.response.ReassessResult;
import dev.alvo.pieria.api.response.TaskStatusResponse;
import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.log.ProgressReporter;
import dev.alvo.pieria.cli.modules.daemon.DaemonUrls;
import dev.alvo.pieria.cli.modules.task.TaskPoller;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.client.HealthClient;
import dev.alvo.pieria.client.ImportanceClient;
import dev.alvo.pieria.client.TaskClient;
import dev.alvo.pieria.client.exception.DaemonClientException;
import dev.alvo.pieria.client.exception.DaemonUnavailableException;
import dev.alvo.pieria.mapping.ProfileResolver;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.Callable;

/** {@code pieria assess} — see how far importance assessment has got, and re-assess a space. */
@Command(
  name = "assess",
  description = "Importance assessment: show its progress or re-assess a space",
  mixinStandardHelpOptions = true,
  subcommands = {AssessCommand.Status.class, AssessCommand.Reassess.class}
)
public final class AssessCommand implements Runnable {

  @Spec
  CommandSpec spec;

  @Override
  public void run() {
    throw new CommandLine.ParameterException(spec.commandLine(), "Specify a subcommand: status or reassess.");
  }

  /** Shared options, profile resolution, health check and the daemon-down message. */
  abstract static class Base implements Callable<Integer> {
    final Logger log = new Logger();

    @Option(names = "--project-dir", description = "Project directory used to auto-derive the profile (default: current directory).")
    Path projectDir = Path.of("");

    @Option(names = "--profile", description = "Explicit profile slug; omit to auto-derive per directory.")
    String profile;

    @Option(names = "--daemon-url", description = "Daemon base URL (default: $PIERIA_DAEMON_URL or http://127.0.0.1:8077).")
    String daemonUrl;

    abstract int run(String url, String profile);

    abstract String commandName();

    @Override
    public Integer call() {
      String resolved = profile != null && !profile.isBlank()
        ? ProfileResolver.normalize(profile)
        : ProfileResolver.create(projectDir.toAbsolutePath().normalize()).resolve();
      String url = DaemonUrls.resolve(daemonUrl);
      if (!new HealthClient(url, BuildInfo.clientIdentity()).reachable()) {
        return daemonDown(url);
      }
      try {
        return run(url, resolved);
      } catch (DaemonUnavailableException e) {
        return daemonDown(url);
      } catch (DaemonClientException e) {
        log.error("pieria assess {} failed: {}", commandName(), e.getMessage());
        return 1;
      }
    }

    int daemonDown(String url) {
      log.error("Pieria daemon is not reachable at {}.", url);
      log.error("Start it with 'docker compose up -d' and re-run 'pieria assess {}'.", commandName());
      return 3;
    }

    static String count(long value) {
      return String.format(Locale.ROOT, "%,d", value);
    }
  }

  @Command(name = "status", description = "Show how many memories wait for assessment", mixinStandardHelpOptions = true)
  static final class Status extends Base {
    @Override
    String commandName() {
      return "status";
    }

    @Override
    int run(String url, String profile) {
      AssessmentStatusResponse status = new ImportanceClient(url, BuildInfo.clientIdentity()).status(profile);
      log.info("Assessment · {}", profile);
      log.info("{} queued", count(status.queued()));
      log.info("{} failed", count(status.failed()));
      log.info("{} assessable", count(status.assessable()));
      log.info("Last assessed: {}", status.lastAssessedAt() == null ? "never" : status.lastAssessedAt());
      if (status.runningTaskId() != null) {
        log.info("Re-assess running: {}", status.runningTaskId());
      }
      return 0;
    }
  }

  @Command(name = "reassess", description = "Queue every assessable memory of a space again", mixinStandardHelpOptions = true)
  static final class Reassess extends Base {
    private static final ObjectMapper MAPPER = JsonMapper.builder()
      .configure(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES, false)
      .build();

    @Option(names = "--wait", description = "Follow the re-assess task until it ends.")
    boolean wait;

    @Override
    String commandName() {
      return "reassess";
    }

    @Override
    int run(String url, String profile) {
      ReassessResponse started = new ImportanceClient(url, BuildInfo.clientIdentity()).reassess(profile);
      log.info("Re-assess task {}{}", started.taskId(), started.alreadyRunning() ? " (already running)" : "");
      log.info("{} re-queued", count(started.requeued()));
      if (!wait) {
        return 0;
      }
      ProgressReporter reporter = new ProgressReporter();
      TaskStatusResponse task;
      try {
        task = new TaskPoller(new TaskClient(url, BuildInfo.clientIdentity())).await(started.taskId(), reporter);
      } finally {
        reporter.finish();
      }
      if ("SUCCEEDED".equals(task.status())) {
        report(task.result());
        return 0;
      }
      log.error("Re-assess failed: {}",
        task.errorMessage() == null ? "task " + task.status().toLowerCase(Locale.ROOT) : task.errorMessage());
      return 1;
    }

    private void report(JsonNode node) {
      ReassessResult result = node == null ? null : MAPPER.treeToValue(node, ReassessResult.class);
      if (result == null) {
        log.info("Done.");
        return;
      }
      log.info("Done. {} re-queued, {} remaining{}.", count(result.requeued()), count(result.remaining()),
        result.cancelled() ? ", cancelled" : "");
    }
  }
}
