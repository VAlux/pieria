package dev.alvo.pieria.cli.command.filecontext;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.filecontext.ClaudeCodeFileHook;
import dev.alvo.pieria.cli.modules.filecontext.FileBindings;
import dev.alvo.pieria.cli.modules.hook.HarnessHookSpec;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;

@Command(name = "disable", mixinStandardHelpOptions = true, description = "Switch it off for this checkout. Links and memories stay.")
public final class FileContextDisableCommand implements Callable<Integer> {

  private final Logger log = new Logger();

  @Option(names = "--project-dir", description = "Folder the agent is started in (default: current directory).")
  Path projectDir = Path.of("");

  @Override
  public Integer call() {
    try {
      log.info(disable(projectDir.toAbsolutePath().normalize(), log) ? "Off." : "It was not on here.");
      return 0;
    } catch (IOException e) {
      log.error("{}", e.getMessage());
      return 1;
    }
  }

  /** The binding goes first: without it a hook that is still installed says nothing. */
  public static boolean disable(Path project, Logger log) throws IOException {
    var bindings = FileBindings.ofUser();
    String harness = HarnessHookSpec.CLAUDE_CODE.id();
    var binding = bindings.around(project, harness).orElse(null);
    boolean removed = binding != null && bindings.remove(binding.root(), harness);
    new ClaudeCodeFileHook().uninstall(project, log);
    return removed;
  }
}
