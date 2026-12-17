package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.stack.ComposeProject;
import dev.alvo.pieria.cli.modules.stack.ComposeTemplate;
import dev.alvo.pieria.cli.modules.stack.DockerCli;
import dev.alvo.pieria.cli.modules.stack.ManagedStack;
import dev.alvo.pieria.cli.modules.stack.StackLauncher;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Callable;

/** {@code pieria restart} — restarts the daemon container, for settings that apply at startup. */
@Command(name = "restart", description = "Restart the Pieria daemon container.", mixinStandardHelpOptions = true)
public final class DaemonRestartCommand implements Callable<Integer> {

  @Option(names = "--timeout", defaultValue = "120", paramLabel = "<seconds>",
    description = "How long to wait for Pieria to become healthy (default: ${DEFAULT-VALUE}).")
  int timeoutSeconds;

  private final Logger log = new Logger();

  @Override
  public Integer call() {
    ManagedStack stack = ManagedStack.locate();
    Optional<DockerCli> docker = DockerCli.locate();
    if (!ManagedStackCommands.requireSetUp(stack, docker, log) || !ManagedStackCommands.engineChecks(log)) {
      return 1;
    }
    ComposeProject project = new ComposeProject(docker.orElseThrow(), stack.directory());
    // Restarting only the daemon leaves a stopped console stopped, and then nothing answers.
    boolean consoleRunning = project.containers().stream()
      .anyMatch(container -> container.service().equals("console") && container.state().equals("running"));
    if (!consoleRunning) {
      log.error("Pieria's containers are stopped. Run `pieria start`.");
      return 1;
    }
    int code = project.restart("daemon");
    if (code != 0) {
      log.error("Docker Compose could not restart the daemon (exit {}).", code);
      return 1;
    }
    Optional<String> url = new StackLauncher(docker.orElseThrow(), stack, ComposeTemplate.embedded(), log)
      .awaitHealthy(Duration.ofSeconds(timeoutSeconds));
    url.ifPresent(consoleUrl -> ManagedStackCommands.printRunning(log, consoleUrl));
    return url.isPresent() ? 0 : 1;
  }
}
