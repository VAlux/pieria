package dev.alvo.pieria.api.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * A person's decision about one comparison.
 *
 * @param action             keep the correction, revise it to {@code text}, or flag a conflict because of {@code text}
 * @param statementRevision  which of the source's statements a flag is about; may be left out when there is only one
 * @param version            the comparison as it was shown
 * @param previewToken       from the preview; required to apply
 */
public record SourceChangeRequest(
  @NotBlank @Pattern(regexp = "keep|revise|flag") String action,
  @Size(max = 4000) String text,
  @Size(max = 256) String statementRevision,
  @NotBlank @Size(max = 64) String version,
  @Size(max = 64) String previewToken) {
}
