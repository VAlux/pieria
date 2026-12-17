package dev.alvo.pieria.cli.testsupport;

import java.nio.file.Path;

/**
 * Points {@code user.home} at a temporary directory for one test, so the CLI's install root (and the
 * Compose directory it manages) lands there. The Gradle test task blanks {@code PIERIA_HOME}.
 */
public final class TempUserHome implements AutoCloseable {

  private final String original;

  private TempUserHome(Path home) {
    this.original = System.getProperty("user.home");
    System.setProperty("user.home", home.toString());
  }

  public static TempUserHome at(Path home) {
    return new TempUserHome(home);
  }

  /** The directory the CLI manages under this home on Linux and macOS. */
  public static Path managedDirectory(Path home) {
    return home.resolve(".local").resolve("share").resolve("pieria").resolve("compose");
  }

  @Override
  public void close() {
    System.setProperty("user.home", original);
  }
}
