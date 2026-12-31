package dev.alvo.pieria.cli.modules.filecontext;

import dev.alvo.pieria.tools.Hash;
import dev.alvo.pieria.tools.io.FileOps;
import dev.alvo.pieria.tools.os.AppDirs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Names a session's current context window. Hooks are separate processes, so the name lives in a small file. It changes
 * whenever the window may have lost text, and what was sent before is then offered again.
 */
public final class ContextWindows {

  /** The daemon forgets a window after a day, so a name this old can no longer hide anything. */
  private static final Duration KEEP = Duration.ofDays(7);
  private static final String FIRST = "first";

  private final Path directory;

  private ContextWindows(Path directory) {
    this.directory = directory;
  }

  public static ContextWindows ofUser() {
    return new ContextWindows(AppDirs.defaultDataRoot().resolve("context-windows"));
  }

  public String current(String session) throws IOException {
    Path file = file(session);
    return Files.exists(file) ? Files.readString(file) : FIRST;
  }

  /** Starts a new window for {@code session}, replacing the name whole because another hook may be reading it. */
  public void renew(String session) throws IOException {
    Path next = directory.resolve(UUID.randomUUID() + ".new");
    FileOps.writeFile(next, UUID.randomUUID().toString());
    Files.move(next, file(session), StandardCopyOption.REPLACE_EXISTING);
    sweep();
  }

  private void sweep() throws IOException {
    Instant cutoff = Instant.now().minus(KEEP);
    try (var files = Files.list(directory)) {
      files.filter(file -> older(file, cutoff)).forEach(FileOps::deleteRecursivelyQuietly);
    }
  }

  private static boolean older(Path file, Instant cutoff) {
    try {
      return Files.getLastModifiedTime(file).toInstant().isBefore(cutoff);
    } catch (IOException | UncheckedIOException e) {
      return false;
    }
  }

  private Path file(String session) {
    return directory.resolve(Hash.hash128(session));
  }
}
