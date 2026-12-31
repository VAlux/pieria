package dev.alvo.pieria.cli.modules.filecontext;

import dev.alvo.pieria.tools.RepoPath;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.StringJoiner;

/** Turns a file on this machine into the path its checkout knows it by. */
public final class CheckoutPaths {

  private CheckoutPaths() {
  }

  /**
   * {@code file} relative to {@code root}, with forward slashes. Empty when it lies elsewhere once links are followed, or has
   * a name the daemon refuses. The file itself may be gone: then its nearest existing folder decides.
   *
   * @param root a real path
   */
  public static Optional<String> relative(Path root, Path file) {
    Path absolute = file.toAbsolutePath().normalize();
    Path existing = absolute;
    while (existing != null && !Files.exists(existing)) {
      existing = existing.getParent();
    }
    if (existing == null) {
      return Optional.empty();
    }
    Path real;
    try {
      real = existing.toRealPath();
    } catch (IOException e) {
      return Optional.empty();
    }
    if (!existing.equals(absolute)) {
      real = real.resolve(existing.relativize(absolute));
    }
    if (!real.startsWith(root) || real.equals(root)) {
      return Optional.empty();
    }
    StringJoiner path = new StringJoiner("/");
    root.relativize(real).forEach(part -> path.add(part.toString()));
    return Optional.of(path.toString()).filter(p -> p.length() <= RepoPath.MAX_LENGTH && p.matches(RepoPath.REGEX));
  }
}
