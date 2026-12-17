package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.stack.ComposeProject;
import dev.alvo.pieria.cli.modules.stack.DockerCli;
import dev.alvo.pieria.cli.modules.stack.ManagedStack;
import picocli.CommandLine.Command;

import java.util.Optional;
import java.util.concurrent.Callable;

/** {@code pieria stop} — stops the containers and keeps them and their data. */
@Command(name = "stop", description = "Stop Pieria's containers.", mixinStandardHelpOptions = true)
public final class DaemonStopCommand implements Callable<Integer> {

  private final Logger log = new Logger();

  @Override
  public Integer call() {
    ManagedStack stack = ManagedStack.locate();
    Optional<DockerCli> docker = DockerCli.locate();
    if (!ManagedStackCommands.requireSetUp(stack, docker, log) || !ManagedStackCommands.engineChecks(log)) {
      return 1;
    }
    return new ComposeProject(docker.orElseThrow(), stack.directory()).stop() == 0 ? 0 : 1;
  }
}
