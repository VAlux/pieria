package dev.alvo.pieria.domain.freshness;

import java.time.Instant;

/** A person's statement that one assertion revision matters to any work under {@code path} of a checkout. */
public record FolderLink(String id, String memoryId, String revisionId, String repository, String path, Instant linkedAt) {

  /** A link, and whether the call that returned it created it. */
  public record Attached(FolderLink link, boolean created) {
  }
}
