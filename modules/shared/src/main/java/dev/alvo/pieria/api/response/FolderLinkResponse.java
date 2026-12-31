package dev.alvo.pieria.api.response;

import java.time.Instant;
import java.util.List;

/** A folder a person tied a memory to. */
public record FolderLinkResponse(String id, String memoryId, String repositoryId, String path, Instant linkedAt) {

  public record Listing(List<FolderLinkResponse> folders) {
  }
}
