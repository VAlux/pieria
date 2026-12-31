package dev.alvo.pieria.cli.command.harness;

import dev.alvo.pieria.cli.command.filecontext.FileContextDisableCommand;
import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.harness.HarnessInstaller;
import dev.alvo.pieria.cli.modules.harness.HarnessRegistry;
import dev.alvo.pieria.cli.modules.harness.Scope;
import dev.alvo.pieria.cli.modules.harness.WiringContext;
import dev.alvo.pieria.cli.modules.harness.WiringContextFactory;
import dev.alvo.pieria.cli.modules.hook.HarnessHookSpec;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * {@code pieria harness uninstall <name>} — remove only Pieria's MCP server and hook entries for a
 * harness, leaving unrelated config untouched.
 */
@Command(
  name = "uninstall",
  description = "Remove Pieria's MCP server and hooks for a harness.",
  mixinStandardHelpOptions = true
)
public final class HarnessUninstallCommand implements Callable<Integer> {

  private final HarnessRegistry registry = new HarnessRegistry();
  private final Logger log = new Logger();
  @Parameters(index = "0", paramLabel = "HARNESS", description = "Harness id: claude-code, codex, opencode")
  String harness;
  @Option(names = "--user", description = "Target user-level config (~) instead of the current project.")
  boolean user;
  @Option(names = "--project-dir", description = "Project directory for project scope (default: current directory).")
  Path projectDir = Path.of("");
  @Option(names = "--dry-run", description = "Print intended changes without writing.")
  boolean dryRun;

  @Override
  public Integer call() {
    HarnessInstaller installer = registry.find(harness).orElse(null);
    if (installer == null) {
      log.error("Unknown harness '{}'. Known harnesses: {}", harness, String.join(", ", registry.ids()));
      return 2;
    }

    Scope scope = user ? Scope.USER : Scope.PROJECT;
    WiringContext ctx = WiringContextFactory.from(scope, projectDir, null, null, dryRun, log);

    log.info("{} Pieria from {} ({} scope){}",
      dryRun ? "Would unwire" : "Unwiring", installer.id(), scope.name().toLowerCase(java.util.Locale.ROOT),
      dryRun ? " [dry-run]" : "");
    try {
      installer.uninstall(ctx);
      if (!user && !dryRun && installer.id().equals(HarnessHookSpec.CLAUDE_CODE.id())
        && FileContextDisableCommand.disable(ctx.projectDir(), log)) {
        log.info("File context is off here too.");
      }
    } catch (IOException e) {
      log.error("Failed to unwire {}: {}", installer.id(), e.getMessage());
      return 1;
    }
    return 0;
  }
}
