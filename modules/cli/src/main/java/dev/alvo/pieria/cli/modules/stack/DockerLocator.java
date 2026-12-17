package dev.alvo.pieria.cli.modules.stack;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Optional;

/** Finds the {@code docker} executable on a {@code PATH} value, the way a shell would. */
public final class DockerLocator {

  private DockerLocator() {
  }

  /** The first regular, executable {@code docker} ({@code docker.exe} on Windows) on {@code pathValue}. */
  public static Optional<Path> find(String pathValue, boolean windows) {
    if (pathValue == null || pathValue.isBlank()) {
      return Optional.empty();
    }
    String name = windows ? "docker.exe" : "docker";
    for (String entry : pathValue.split(File.pathSeparator)) {
      if (entry.isBlank()) {
        continue;
      }
      try {
        Path candidate = Path.of(entry.strip()).resolve(name);
        if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
          return Optional.of(candidate);
        }
      } catch (InvalidPathException ignored) {
        // A malformed PATH entry is skipped, as a shell would.
      }
    }
    return Optional.empty();
  }
}
