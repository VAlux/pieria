package dev.alvo.pieria.cli.modules.filecontext;

import dev.alvo.pieria.api.response.CodeRepositoriesResponse.Repository;
import dev.alvo.pieria.client.ProfileClient;
import dev.alvo.pieria.mapping.Worktree;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Finds which scanned checkout a folder on this machine belongs to. Only the folder decides: two clones of one project have
 * the same name and remote, and are still two checkouts.
 */
public final class Checkouts {

  /** {@code repository} is null when the profile never scanned this folder. */
  public record Checkout(Path root, String repository) {
  }

  private Checkouts() {
  }

  /**
   * @param wanted the repository id the person named, or null. It is needed when the daemon sees the folder under another
   *               path, as in Docker, and for a worktree that shares the links of another one
   * @throws IllegalArgumentException when {@code wanted} is not one of the profile's checkouts
   */
  public static Checkout find(ProfileClient client, String profile, Path directory, String wanted) throws IOException {
    Path real = directory.toRealPath();
    List<Repository> scanned = client.repositories(profile).repositories();
    Repository around = scanned.stream().filter(r -> real.startsWith(Path.of(r.root())))
      .filter(r -> wanted == null || r.repositoryId().equals(wanted))
      .max(Comparator.comparingInt(r -> Path.of(r.root()).getNameCount())).orElse(null);
    if (around != null) {
      return new Checkout(Path.of(around.root()), around.repositoryId());
    }
    if (wanted != null && scanned.stream().noneMatch(r -> r.repositoryId().equals(wanted))) {
      throw new IllegalArgumentException("Profile '" + profile + "' has no repository " + wanted + "." + known(scanned));
    }
    return new Checkout(Worktree.root(real).orElse(real), wanted);
  }

  public static String known(List<Repository> scanned) {
    return scanned.isEmpty() ? "" : " It has: " + scanned.stream().map(r -> r.repositoryId() + " (" + r.root() + ")")
      .collect(Collectors.joining(", "));
  }
}
