package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.cli.modules.update.CommandRunner;
import dev.alvo.pieria.tools.os.OsFamily;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Runs the {@code docker} command. Short queries are captured; long operations (pulling, starting,
 * following logs) are streamed to the terminal so the user sees Compose's own progress.
 */
public final class DockerCli {

  private static final long CAPTURE_TIMEOUT_SECONDS = 60;

  private final Path executable;

  public DockerCli(Path executable) {
    this.executable = executable;
  }

  /** The {@code docker} on this process's {@code PATH}, if there is one. */
  public static Optional<DockerCli> locate() {
    return DockerLocator.find(System.getenv("PATH"), OsFamily.detect() == OsFamily.WINDOWS).map(DockerCli::new);
  }

  /** Runs {@code docker <args>} and returns its exit code and combined output. */
  public CommandRunner.Result capture(List<String> args) {
    try {
      Process process = new ProcessBuilder(command(args)).redirectErrorStream(true).start();
      process.getOutputStream().close();
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      if (!process.waitFor(CAPTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        return new CommandRunner.Result(-1, "timed out: docker " + String.join(" ", args));
      }
      return new CommandRunner.Result(process.exitValue(), output);
    } catch (IOException e) {
      return new CommandRunner.Result(-1, e.getMessage() == null ? e.toString() : e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new CommandRunner.Result(-1, "interrupted: docker " + String.join(" ", args));
    }
  }

  /** Runs {@code docker <args>} attached to this terminal and returns its exit code. */
  public int stream(List<String> args) {
    try {
      return new ProcessBuilder(command(args)).inheritIO().start().waitFor();
    } catch (IOException e) {
      return -1;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return -1;
    }
  }

  private List<String> command(List<String> args) {
    List<String> command = new ArrayList<>(args.size() + 1);
    command.add(executable.toString());
    command.addAll(args);
    return command;
  }
}
