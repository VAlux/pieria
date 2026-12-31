package dev.alvo.pieria.cli.command.filecontext;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.filecontext.FileBinding;
import dev.alvo.pieria.cli.modules.filecontext.FileBindings;
import picocli.CommandLine.Command;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Callable;

@Command(name = "status", mixinStandardHelpOptions = true, description = "List the checkouts where it is on.")
public final class FileContextStatusCommand implements Callable<Integer> {

  private final Logger log = new Logger();

  @Override
  public Integer call() {
    try {
      List<FileBinding> bindings = FileBindings.ofUser().all();
      if (bindings.isEmpty()) {
        log.info("Off everywhere.");
      }
      for (FileBinding b : bindings) {
        log.info("{}  {}  profile {}  repository {}  {}  {} ms", b.root(), b.harness(), b.profile(), b.repository(), b.daemonUrl(), b.timeoutMs());
      }
      return 0;
    } catch (IOException e) {
      log.error("{}", e.getMessage());
      return 1;
    }
  }
}
