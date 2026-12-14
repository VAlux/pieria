package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.log.Logger;
import picocli.CommandLine.Command;

@Command(name = "logs", description = "Show the Docker Compose command to read logs from the daemon.",
  mixinStandardHelpOptions = true)
public final class DaemonLogsCommand implements Runnable {

  @Override
  public void run() {
    new Logger().info("From the directory containing compose.yaml, run `docker compose logs -f daemon`.");
  }
}
