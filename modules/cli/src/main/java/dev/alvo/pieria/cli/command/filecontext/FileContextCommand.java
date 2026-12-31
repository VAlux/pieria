package dev.alvo.pieria.cli.command.filecontext;

import picocli.CommandLine;
import picocli.CommandLine.Command;

/** {@code pieria file-context} — whether an agent is told by itself what people tied to the files it works on. */
@Command(
  name = "file-context",
  description = "Tell a coding agent what you tied to a file when it opens or changes it. Off until you enable it.",
  mixinStandardHelpOptions = true,
  subcommands = {FileContextEnableCommand.class, FileContextDisableCommand.class, FileContextStatusCommand.class}
)
public final class FileContextCommand implements Runnable {

  @Override
  public void run() {
    CommandLine.usage(this, System.out);
  }
}
