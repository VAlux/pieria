package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.cli.modules.update.CommandRunner;
import dev.alvo.pieria.tools.os.OsFamily;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs the {@code docker} command. Short queries are captured; long operations (pulling, starting,
 * following logs) are streamed to the terminal so the user sees Compose's own progress.
 */
public final class DockerCli {

  private static final Duration CAPTURE_TIMEOUT = Duration.ofSeconds(60);
  /** How long to wait for output still in the pipe once the process itself has ended. */
  private static final Duration DRAIN_GRACE = Duration.ofSeconds(2);

  private final Path executable;
  private final Duration captureTimeout;

  public DockerCli(Path executable) {
    this(executable, CAPTURE_TIMEOUT);
  }

  /** A {@code docker} whose captured calls give up after {@code captureTimeout}. */
  public DockerCli(Path executable, Duration captureTimeout) {
    this.executable = executable;
    this.captureTimeout = captureTimeout;
  }

  /** The {@code docker} on this process's {@code PATH}, if there is one. */
  public static Optional<DockerCli> locate() {
    return DockerLocator.find(System.getenv("PATH"), OsFamily.detect() == OsFamily.WINDOWS).map(DockerCli::new);
  }

  /**
   * Runs {@code docker <args>} and returns its exit code and output. A successful call returns stdout
   * only, so warnings Docker prints on stderr never reach a JSON parser; a failed call returns both,
   * because the reason is usually on stderr. A call that does not finish within the capture timeout
   * is killed, so a wedged engine cannot hang a command.
   */
  public CommandRunner.Result capture(List<String> args) {
    Process process;
    try {
      process = new ProcessBuilder(command(args)).start();
      process.getOutputStream().close();
    } catch (IOException e) {
      return new CommandRunner.Result(-1, e.getMessage() == null ? e.toString() : e.getMessage());
    }
    FutureTask<String> stdout = drain(process.getInputStream());
    FutureTask<String> stderr = drain(process.getErrorStream());
    try {
      if (!process.waitFor(captureTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        return new CommandRunner.Result(-1, "Docker did not answer within " + captureTimeout.toSeconds()
          + " seconds: docker " + String.join(" ", args));
      }
      int code = process.exitValue();
      String out = collect(stdout);
      return new CommandRunner.Result(code, code == 0 ? out : out + collect(stderr));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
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

  private static FutureTask<String> drain(InputStream stream) {
    FutureTask<String> task = new FutureTask<>(() -> {
      try (stream) {
        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      }
    });
    Thread.ofVirtual().start(task);
    return task;
  }

  private static String collect(FutureTask<String> task) throws InterruptedException {
    try {
      return task.get(DRAIN_GRACE.toMillis(), TimeUnit.MILLISECONDS);
    } catch (ExecutionException | TimeoutException e) {
      return "";
    }
  }
}
