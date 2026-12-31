package dev.alvo.pieria.api.request;

import dev.alvo.pieria.tools.RepoPath;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body of POST /v1/profiles/{name}/memories/{id}/folders: the assertion revision, as the person saw it, matters to work
 * anywhere under {@code path}.
 *
 * @param repositoryId the checkout, from GET /v1/profiles/{name}/code/repositories; needed only when several hold the folder
 */
public record FolderLinkRequest(
  @NotBlank String revisionId,
  @NotBlank @Size(max = RepoPath.MAX_LENGTH) @Pattern(regexp = RepoPath.REGEX) String path,
  @Pattern(regexp = ContextRequest.REPOSITORY_REGEX) String repositoryId) {
}
