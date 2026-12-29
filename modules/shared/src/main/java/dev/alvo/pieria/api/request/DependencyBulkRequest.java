package dev.alvo.pieria.api.request;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/** Body of POST /v1/profiles/{name}/dependencies and /dependencies/dismissals: suggestions as they were shown. */
public record DependencyBulkRequest(@NotEmpty @Size(max = 200) List<@NotNull @Valid Item> items) {

  /** @param fingerprint what the target held when it was shown; a link to something else by now is refused as stale */
  public record Item(@NotBlank String revisionId, @NotBlank String target, @NotBlank String fingerprint) {
  }
}
