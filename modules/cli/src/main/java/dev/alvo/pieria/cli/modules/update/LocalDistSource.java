package dev.alvo.pieria.cli.modules.update;

import java.nio.file.Files;
import java.nio.file.Path;

/** Validates an unpacked CLI distribution before updating the installed executable. */
public final class LocalDistSource implements BinarySource {

  private final Path distDir;
  private final Platform platform;

  public LocalDistSource(Path distDir, Platform platform) {
    this.distDir = distDir.toAbsolutePath().normalize();
    this.platform = platform;
  }

  @Override
  public StagedDist resolve() {
    if (!Files.isDirectory(distDir)) {
      throw new UpdateException("distribution directory not found: " + distDir
        + "\nBuild it first with `./gradlew :cli:cliDist`.");
    }
    StagedDist dist = new StagedDist(distDir);
    requireFile(dist.binDir().resolve(platform.exeName("pieria")));
    return dist;
  }

  @Override
  public String describe() {
    return "local CLI distribution at " + distDir;
  }

  private void requireFile(Path file) {
    if (!Files.isRegularFile(file)) {
      throw new UpdateException("malformed distribution at " + distDir + ": missing " + distDir.relativize(file));
    }
  }
}
