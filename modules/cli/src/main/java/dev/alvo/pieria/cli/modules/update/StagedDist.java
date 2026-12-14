package dev.alvo.pieria.cli.modules.update;

import dev.alvo.pieria.tools.io.FileOps;

import java.nio.file.Path;

/**
 * An unpacked CLI distribution with its executable and version stamp under {@code bin/}.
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

  @Override
  public void close() {
    FileOps.deleteRecursivelyQuietly(temporaryRoot);
  }
}
