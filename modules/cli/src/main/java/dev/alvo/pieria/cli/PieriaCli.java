package dev.alvo.pieria.cli;

import dev.alvo.pieria.cli.command.assess.AssessCommand;
import dev.alvo.pieria.cli.command.config.ConfigCommand;
import dev.alvo.pieria.cli.command.context.ContextCommand;
import dev.alvo.pieria.cli.command.usage.UsageCommand;
import dev.alvo.pieria.cli.command.filecontext.FileContextCommand;
import dev.alvo.pieria.cli.command.cluster.ClusterCommand;
import dev.alvo.pieria.cli.command.daemon.DaemonLogsCommand;
import dev.alvo.pieria.cli.command.daemon.DaemonRestartCommand;
import dev.alvo.pieria.cli.command.daemon.DaemonStartCommand;
import dev.alvo.pieria.cli.command.daemon.DaemonStatusCommand;
import dev.alvo.pieria.cli.command.daemon.SetupCommand;
import dev.alvo.pieria.cli.command.daemon.DaemonStopCommand;
import dev.alvo.pieria.cli.command.harness.HarnessCommand;
import dev.alvo.pieria.cli.command.hook.HookCommand;
import dev.alvo.pieria.cli.command.init.OnboardCommand;
import dev.alvo.pieria.cli.command.mcp.McpCommand;
import dev.alvo.pieria.cli.command.models.ModelsCommand;
import dev.alvo.pieria.cli.command.profile.ProfileCommand;
import dev.alvo.pieria.cli.command.now.NowCommand;
import dev.alvo.pieria.cli.command.sleep.SleepCommand;
import dev.alvo.pieria.cli.command.task.TaskCommand;
import dev.alvo.pieria.cli.command.update.UpdateCommand;
import picocli.CommandLine;
import picocli.CommandLine.Command;

/**
 * Host entry point for Pieria commands, harness hooks, and the stdio MCP server.
 * Most commands are grouped as
 * {@code pieria <noun> <verb>}; daemon lifecycle verbs ({@code status}, {@code start}, {@code stop},
 * {@code restart}, {@code logs}) sit at the root for quick access.
 */
@Command(
  name = "pieria",
  mixinStandardHelpOptions = true,
  versionProvider = VersionProvider.class,
  description = "Persistent memory layer for AI agents.",
  subcommands = {
    HarnessCommand.class,
    McpCommand.class,
    ProfileCommand.class,
    ContextCommand.class,
    UsageCommand.class,
    FileContextCommand.class,
    ClusterCommand.class,
    OnboardCommand.class,
    SleepCommand.class,
    ModelsCommand.class,
    NowCommand.class,
    AssessCommand.class,
    TaskCommand.class,
    SetupCommand.class,
    DaemonStatusCommand.class,
    DaemonStartCommand.class,
    DaemonStopCommand.class,
    DaemonRestartCommand.class,
    DaemonLogsCommand.class,
    UpdateCommand.class,
    ConfigCommand.class,
    HookCommand.class,
    dev.alvo.pieria.cli.command.harvest.HarvesterCommand.class,
    dev.alvo.pieria.cli.command.harvest.SourceCommand.class
  }
)
public final class PieriaCli implements Runnable {

  static void main(String[] args) {
    int exitCode = new CommandLine(new PieriaCli()).execute(args);
    // On success the MCP SDK keeps its stdio threads alive until the client closes stdin.
    if (exitCode != 0) {
      System.exit(exitCode);
    }
  }

  @Override
  public void run() {
    // No subcommand given: show usage.
    CommandLine.usage(this, System.out);
  }
}
