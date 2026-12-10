package dev.alvo.pieria.cli.modules.update;

import dev.alvo.pieria.tools.io.FileOps;

import java.nio.file.Path;

/**
 * A resolved native distribution staged on disk and ready to install from. Mirrors the layout
 * produced by the {@code nativeDist} Gradle task and the release archive: native binaries (and a
 * {@code version.txt}) under {@code bin/}, with browser assets under {@code console/}.
 *
 * @param root the staging directory containing {@code bin/}
 * @param temporaryRoot directory owned by a release download, or null for a local distribution
 */
public record StagedDist(Path root, Path temporaryRoot) implements AutoCloseable {

  public StagedDist(Path root) {
    this(root, null);
  }

  public Path binDir() {
    return root.resolve("bin");
  }

  public Path consoleDir() {
    return root.resolve("console");
  }

  @Override
  public void close() {
    FileOps.deleteRecursivelyQuietly(temporaryRoot);
  }
}
