package dev.alvo.pieria.cli.modules.update;

import dev.alvo.pieria.tools.io.FileOps;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Swaps the staged native binaries into the install dir. Each replacement ends in a single
 * {@code ATOMIC_MOVE} of a fully-prepared file over the target, so there is never a window where the
 * target is missing. Originals are backed up first; any mid-swap failure rolls every already-swapped
 * binary back.
 *
 * <p>How the original is set aside depends on {@link Platform#locksRunningBinaries()}:
 *
 * <ul>
 *   <li><b>Unix</b> — the original is <em>copied</em> to {@code .bak} and then overwritten. A live
 *       Claude Code session's {@code pieria-gateway} keeps running off its old inode, which the
 *       replacement leaves untouched.
 *   <li><b>Windows</b> — the OS refuses to overwrite a running image file, but it does permit
 *       <em>renaming</em> one. So the original is moved to {@code .bak}, freeing the name for the
 *       new binary while any live process carries on executing from the renamed file. The
 *       consequence is that {@code .bak} usually cannot be deleted at the end of the run (the
 *       process holding it is still alive — including {@code pieria.exe} updating itself, which is
 *       by then running from its own {@code .bak}). The next confirmed update clears backups that
 *       are no longer locked.
 * </ul>
 */
public final class BinarySwapper {

  private final Platform platform;

  public BinarySwapper(Platform platform) {
    this.platform = platform;
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException ignored) {
      // best-effort
    }
  }

  /**
   * Swap all artifacts of {@code dist} into the install layout. Rolls back on failure.
   */
  public void swap(StagedDist dist, InstallLayout install) {
    swap(dist, install, () -> true);
  }

  /** Retains the previous installation's backups if the new installation cannot be confirmed. */
  public boolean swap(StagedDist dist, InstallLayout install, BooleanSupplier confirm) {
    Runnable commit = prepare(dist, install);
    if (!confirm.getAsBoolean()) {
      return false;
    }
    commit.run();
    return true;
  }

  private Runnable prepare(StagedDist dist, InstallLayout install) {
    Path sourceConsole = dist.consoleDir();
    if (!Files.isDirectory(sourceConsole)) {
      // Older, bin-only distributions remain usable when explicitly requested.
      return swapNative(dist, install.binDir());
    }
    Path target = install.consoleDir();
    Path staged = target.resolveSibling("console.new");
    Path backup = target.resolveSibling("console.bak");
    try {
      // An interrupted earlier update may have left only the backup behind.
      if (!Files.exists(target) && Files.exists(backup)) move(backup, target);
      boolean hadConsole = Files.exists(target);
      if (!Files.isRegularFile(sourceConsole.resolve("index.html"))) {
        throw new UpdateException("malformed distribution: missing console/index.html");
      }
      deleteTree(staged);
      deleteTree(backup);
      copyTree(sourceConsole, staged);
      if (hadConsole) move(target, backup);
      move(staged, target);
      Runnable commitBinaries;
      try {
        commitBinaries = swapNative(dist, install.binDir());
      } catch (RuntimeException failure) {
        try {
          deleteTree(target);
          if (hadConsole) move(backup, target);
        } catch (IOException restoreFailure) {
          failure.addSuppressed(restoreFailure);
        }
        throw failure;
      }
      return () -> {
        commitBinaries.run();
        try { deleteTree(backup); } catch (IOException ignored) { /* clean on the next update */ }
      };
    } catch (IOException e) {
      try {
        if (Files.exists(backup)) {
          deleteTree(target);
          move(backup, target);
        }
      } catch (IOException restoreFailure) {
        e.addSuppressed(restoreFailure);
      }
      throw new UpdateException("console swap failed: " + e.getMessage(), e);
    } finally {
      try { deleteTree(staged); } catch (IOException ignored) { }
    }
  }

  private static void copyTree(Path source, Path target) throws IOException {
    try (Stream<Path> entries = Files.walk(source)) {
      for (Path path : entries.toList()) {
        if (Files.isSymbolicLink(path)) throw new IOException("console archive contains a symbolic link: " + path);
        Path destination = target.resolve(source.relativize(path));
        if (Files.isDirectory(path)) Files.createDirectories(destination);
        else Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) return;
    try (Stream<Path> entries = Files.walk(root)) {
      for (Path path : entries.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private Runnable swapNative(StagedDist dist, Path binDir) {
    try {
      Files.createDirectories(binDir);
    } catch (IOException e) {
      throw new UpdateException("could not create install dir " + binDir + ": " + e.getMessage(), e);
    }
    List<Swapped> done = new ArrayList<>();
    try {
      for (String name : BinarySource.BINARIES) {
        String exe = platform.exeName(name);
        Path src = dist.binDir().resolve(exe);
        Path target = binDir.resolve(exe);
        restoreMissingBinary(target);
        swapOne(src, target, done);
      }
      for (String name : BinarySource.OPTIONAL_BINARIES) {
        String exe = platform.exeName(name);
        Path src = dist.binDir().resolve(exe);
        if (Files.isRegularFile(src)) {
          Path target = binDir.resolve(exe);
          restoreMissingBinary(target);
          swapOne(src, target, done);
        }
      }
    } catch (RuntimeException | IOException failure) {
      rollback(done, failure);
      throw failure instanceof UpdateException ue ? ue
        : new UpdateException("binary swap failed: " + failure.getMessage(), failure);
    }
    return () -> {
      copyVersionStamp(dist.binDir(), binDir);
      sweepStale(binDir);
    };
  }

  /**
   * Stage {@code src} as a sibling temp file, harden + chmod it, set an existing target aside, then
   * atomically move the staged file over the target.
   */
  private void swapOne(Path src, Path target, List<Swapped> done) throws IOException {
    if (!Files.isRegularFile(src)) {
      throw new UpdateException("missing artifact in distribution: " + src.getFileName());
    }
    Path staged = target.resolveSibling(target.getFileName() + ".new");
    Path backup = freeBackupPath(target);
    try {
      Files.copy(src, staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
      platform.harden(staged);
      FileOps.makeExecutable(staged);
      boolean hadOriginal = Files.exists(target);
      if (hadOriginal) {
        if (platform.locksRunningBinaries()) {
          // Renaming a running image is permitted where overwriting it is not.
          move(target, backup);
        } else {
          Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        }
      }
      done.add(new Swapped(target, backup, hadOriginal));
      move(staged, target);
    } finally {
      deleteQuietly(staged);
    }
  }

  /**
   * Pick a backup path for {@code target}, preserving any backup held from a previous attempt.
   */
  private static Path freeBackupPath(Path target) {
    Path backup = target.resolveSibling(target.getFileName() + ".bak");
    return Files.exists(backup)
      ? target.resolveSibling(target.getFileName() + ".bak." + System.currentTimeMillis())
      : backup;
  }

  private void restoreMissingBinary(Path target) throws IOException {
    if (Files.exists(target)) {
      return;
    }
    String prefix = target.getFileName() + ".bak";
    try (Stream<Path> entries = Files.list(target.getParent())) {
      Path backup = entries.filter(path -> {
        String name = path.getFileName().toString();
        return Files.isRegularFile(path) && (name.equals(prefix) || name.startsWith(prefix + "."));
      }).min(Path::compareTo).orElse(null);
      if (backup != null) {
        move(backup, target);
      }
    }
  }

  /**
   * Best-effort removal of {@code .new}/{@code .bak} leftovers in {@code binDir}. Anything still
   * locked is skipped and retried on the next update.
   */
  private static void sweepStale(Path binDir) {
    try (Stream<Path> entries = Files.list(binDir)) {
      entries.filter(BinarySwapper::isSwapLeftover).forEach(BinarySwapper::deleteQuietly);
    } catch (IOException ignored) {
      // best-effort: an unreadable install dir surfaces on the swap itself
    }
  }

  private static boolean isSwapLeftover(Path path) {
    String name = path.getFileName().toString();
    return name.endsWith(".new") || name.endsWith(".bak") || name.contains(".bak.");
  }

  private void move(Path from, Path to) throws IOException {
    try {
      Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (java.nio.file.AtomicMoveNotSupportedException e) {
      Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private void rollback(List<Swapped> done, Throwable failure) {
    for (int i = done.size() - 1; i >= 0; i--) {
      Swapped s = done.get(i);
      try {
        if (s.hadOriginal() && Files.exists(s.backup())) {
          move(s.backup(), s.target());
        } else if (!s.hadOriginal()) {
          Files.deleteIfExists(s.target());
        }
      } catch (IOException e) {
        failure.addSuppressed(e);
      }
      deleteQuietly(s.target().resolveSibling(s.target().getFileName() + ".new"));
    }
  }

  private void copyVersionStamp(Path fromBin, Path toBin) {
    Path src = fromBin.resolve("version.txt");
    if (Files.isRegularFile(src)) {
      try {
        Files.copy(src, toBin.resolve("version.txt"), StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException ignored) {
        // version stamp is informational only
      }
    }
  }

  private record Swapped(Path target, Path backup, boolean hadOriginal) {
  }
}
