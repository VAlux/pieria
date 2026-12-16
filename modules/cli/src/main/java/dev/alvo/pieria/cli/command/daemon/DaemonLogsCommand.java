package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.stack.ComposeProject;
import dev.alvo.pieria.cli.modules.stack.DockerCli;
import dev.alvo.pieria.cli.modules.stack.ManagedStack;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.util.Optional;
import java.util.concurrent.Callable;

/** {@code pieria logs} — shows the daemon's (or the console's) container logs. */
@Command(name = "logs", description = "Show logs from Pieria's containers.", mixinStandardHelpOptions = true)
public final class DaemonLogsCommand implements Callable<Integer> {

  /** The services of Pieria's Compose file. */
  enum Service { daemon, console }

  @Option(names = {"-f", "--follow"}, description = "Keep printing new lines.")
  boolean follow;

  @Option(names = "--tail", defaultValue = "200", paramLabel = "<lines>",
    description = "Lines to show from the end of the log (default: ${DEFAULT-VALUE}).")
  int tail;

  @Parameters(index = "0", arity = "0..1", defaultValue = "daemon", paramLabel = "<service>",
    description = "daemon or console (default: ${DEFAULT-VALUE}).")
  Service service;

  private final Logger log = new Logger();

  @Override
  public Integer call() {
    ManagedStack stack = ManagedStack.locate();
    Optional<DockerCli> docker = DockerCli.locate();
    if (!ManagedStackCommands.requireSetUp(stack, docker, log) || docker.isEmpty()) {
      if (docker.isEmpty() && stack.isSetUp()) {
        ManagedStackCommands.engineChecks(log);
      }
      return 1;
    }
    return new ComposeProject(docker.get(), stack.directory()).logs(follow, tail, service.name()) == 0 ? 0 : 1;
  }
}
