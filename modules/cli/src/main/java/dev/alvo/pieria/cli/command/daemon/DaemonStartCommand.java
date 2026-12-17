package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.stack.ComposeTemplate;
import dev.alvo.pieria.cli.modules.stack.DockerCli;
import dev.alvo.pieria.cli.modules.stack.ManagedStack;
import dev.alvo.pieria.cli.modules.stack.StackLauncher;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * {@code pieria start} — writes this CLI's Compose file again and brings the containers up, so a
 * changed file or override is applied, then waits for the daemon. {@code pieria update} runs it with
 * the new binary to move the containers to the new release.
 */
@Command(name = "start", description = "Start Pieria's containers.", mixinStandardHelpOptions = true)
public final class DaemonStartCommand implements Callable<Integer> {

  @Option(names = "--timeout", defaultValue = "120", paramLabel = "<seconds>",
    description = "How long to wait for Pieria to become healthy (default: ${DEFAULT-VALUE}).")
  int timeoutSeconds;

  @Option(names = "--force", description = "Start even when the running containers are a newer release than this CLI.")
  boolean force;

  private final Logger log = new Logger();

  @Override
  public Integer call() {
    ManagedStack stack = ManagedStack.locate();
    Optional<DockerCli> docker = DockerCli.locate();
    if (!ManagedStackCommands.requireSetUp(stack, docker, log) || !ManagedStackCommands.preflight(stack, log)) {
      return 1;
    }
    Optional<String> url = new StackLauncher(docker.orElseThrow(), stack, ComposeTemplate.embedded(), log)
      .launch(stack.settings(), Duration.ofSeconds(timeoutSeconds), force);
    url.ifPresent(consoleUrl -> ManagedStackCommands.printRunning(log, consoleUrl));
    return url.isPresent() ? 0 : 1;
  }
}
