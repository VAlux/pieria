package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.tools.os.InstallHome;
import dev.alvo.pieria.tools.os.OsFamily;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The directory this CLI manages, {@code <PIERIA_HOME>/compose/}. The CLI owns {@code compose.yaml}
 * and {@code managed.properties} there and overwrites them freely. {@code compose.override.yaml} and
 * {@code .env} belong to the user: the CLI writes them only when taking over a manual install, and only
 * when they do not exist here yet.
 */
public final class ManagedStack {

  static final String COMPOSE_FILE = "compose.yaml";
  static final String SETTINGS_FILE = "managed.properties";
  private static final List<String> USER_FILES = List.of("compose.override.yaml", ".env");

  private final Path directory;

  public ManagedStack(Path directory) {
    this.directory = directory;
  }

  /** The managed directory under this CLI's install root. */
  public static ManagedStack locate() {
    Path home = InstallHome.forExecutable("pieria", System::getenv, Path.of(System.getProperty("user.home")),
      OsFamily.detect() == OsFamily.WINDOWS);
    return new ManagedStack(home.resolve("compose"));
  }

  public Path directory() {
    return directory;
  }

  /** Whether {@code pieria setup} has written a Compose file here. */
  public boolean isSetUp() {
    return Files.isRegularFile(directory.resolve(COMPOSE_FILE));
  }

  public ManagedSettings settings() {
    try {
      return ManagedSettings.read(directory.resolve(SETTINGS_FILE));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Writes the rendered Compose file and the settings that reproduce it. */
  public void write(ComposeTemplate template, ManagedSettings settings) {
    try {
      Files.createDirectories(directory);
      Files.writeString(directory.resolve(COMPOSE_FILE), template.render(settings), StandardCharsets.UTF_8);
      settings.write(directory.resolve(SETTINGS_FILE));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Copies the user's own files from the directory a manual install ran from, never replacing a file
   * that is already here. Returns the names copied.
   */
  public List<String> adoptFrom(Path oldDirectory) {
    List<String> copied = new ArrayList<>();
    try {
      Files.createDirectories(directory);
      for (String name : USER_FILES) {
        Path source = oldDirectory.resolve(name);
        Path target = directory.resolve(name);
        if (Files.isRegularFile(source) && !Files.exists(target)) {
          Files.copy(source, target);
          copied.add(name);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return copied;
  }
}
