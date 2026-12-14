package dev.alvo.pieria.cli.modules.update;

import dev.alvo.pieria.tools.io.FileOps;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.stream.Stream;

/** Stages and replaces the CLI in place, including when it is running on Windows. */
public final class BinarySwapper {

  private final Platform platform;

  public BinarySwapper(Platform platform) {
    this.platform = platform;
  }

  public void swap(StagedDist dist, InstallLayout install) {
    String name = platform.exeName("pieria");
    Path source = dist.binDir().resolve(name);
    Path bin = install.binDir();
    Path target = bin.resolve(name);
    if (!Files.isRegularFile(source)) {
      throw new UpdateException("missing artifact in distribution: " + source);
    }
    try {
      Files.createDirectories(bin);
      try (var channel = FileChannel.open(bin.resolve(".pieria-update.lock"),
             StandardOpenOption.CREATE, StandardOpenOption.WRITE);
           var lock = channel.tryLock()) {
        if (lock == null) {
          throw new UpdateException("Another Pieria CLI update is in progress.");
        }
        replace(source, target);
        copyVersionStamp(dist.binDir(), bin);
      }
    } catch (OverlappingFileLockException e) {
      throw new UpdateException("Another Pieria CLI update is in progress.", e);
    } catch (IOException e) {
      throw new UpdateException("CLI replacement failed: " + e.getMessage(), e);
    }
  }

  private void replace(Path source, Path target) throws IOException {
    String prefix = target.getFileName() + ".bak.";
    Path backup = target.resolveSibling(prefix + UUID.randomUUID());
    Path staged = Files.createTempFile(target.getParent(), ".pieria-", ".new");
    try {
      Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
      platform.harden(staged);
      FileOps.makeExecutable(staged);
      if (platform.locksRunningBinaries() && Files.exists(target)) {
        move(target, backup);
      }
      try {
        move(staged, target);
      } catch (IOException e) {
        if (Files.exists(backup)) {
          try {
            move(backup, target);
          } catch (IOException restoreFailure) {
            e.addSuppressed(restoreFailure);
          }
        }
        throw e;
      }
      // Windows may still have a running process on a renamed executable.
      try (Stream<Path> entries = Files.list(target.getParent())) {
        entries.filter(path -> path.getFileName().toString().startsWith(prefix))
          .forEach(BinarySwapper::deleteQuietly);
      } catch (IOException ignored) {
        // Old executable backups can be removed after the next update.
      }
    } finally {
      deleteQuietly(staged);
    }
  }

  private static void copyVersionStamp(Path fromBin, Path toBin) {
    Path source = fromBin.resolve("version.txt");
    Path target = toBin.resolve("version.txt");
    Path staged = null;
    try {
      if (!Files.isRegularFile(source)) {
        Files.deleteIfExists(target);
        return;
      }
      staged = Files.createTempFile(toBin, ".pieria-version-", ".new");
      Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING);
      move(staged, target);
    } catch (IOException ignored) {
      deleteQuietly(target);
    } finally {
      if (staged != null) {
        deleteQuietly(staged);
      }
    }
  }

  private static void move(Path from, Path to) throws IOException {
    try {
      Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException ignored) {
      // A running Windows process may still hold its executable.
    }
  }
}
