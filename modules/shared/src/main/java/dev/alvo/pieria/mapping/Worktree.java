package dev.alvo.pieria.mapping;

import dev.alvo.pieria.tools.Hash;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/** Tells one checkout from another without revealing where it is. */
public final class Worktree {

  private Worktree() {
  }

  /**
   * An opaque id of the Git worktree holding {@code dir}, or empty outside one. A linked worktree has a {@code .git} file
   * where the main one has a directory, so each gets its own id even though they share a repository.
   */
  public static Optional<String> id(Path dir) {
    return root(dir).map(root -> Hash.hash128(root.toString()));
  }

  /** The real path of the Git worktree holding {@code dir}, or empty outside one. */
  public static Optional<Path> root(Path dir) {
    try {
      for (Path at = dir.toRealPath(); at != null; at = at.getParent()) {
        if (Files.exists(at.resolve(".git"))) return Optional.of(at);
      }
    } catch (IOException e) {
      // An unreadable directory has no known worktree.
    }
    return Optional.empty();
  }
}
