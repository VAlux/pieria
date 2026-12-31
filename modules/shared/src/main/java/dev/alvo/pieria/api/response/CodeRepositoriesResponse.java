package dev.alvo.pieria.api.response;

import java.time.Instant;
import java.util.List;

/** The checkouts a profile has scanned. */
public record CodeRepositoriesResponse(List<Repository> repositories) {

  /**
   * @param root      the scanned folder as the daemon sees it, which is a container path when the daemon runs in Docker
   * @param scannedAt when the last complete scan began, or null
   */
  public record Repository(String repositoryId, String root, Instant scannedAt) {
  }
}
