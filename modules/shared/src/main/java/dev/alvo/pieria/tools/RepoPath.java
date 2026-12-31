package dev.alvo.pieria.tools;

import java.util.ArrayList;
import java.util.List;

/** A path inside a repository, written with forward slashes and relative to its root. It is a key, never opened as a file. */
public final class RepoPath {

  /**
   * Refuses absolute paths, drive letters, backslashes, control characters, and empty, {@code .} and {@code ..} segments.
   */
  public static final String REGEX = "(?s)(?![A-Za-z]:)(?!.*(^|/)\\.{0,2}(/|$))[^\\\\\\p{Cc}]+";
  public static final int MAX_LENGTH = 1024;

  private RepoPath() {
  }

  /** The folders that hold {@code path}, nearest first. The repository root is not one of them. */
  public static List<String> folders(String path) {
    List<String> folders = new ArrayList<>();
    for (int slash = path.lastIndexOf('/'); slash > 0; slash = path.lastIndexOf('/', slash - 1)) {
      folders.add(path.substring(0, slash));
    }
    return folders;
  }
}
