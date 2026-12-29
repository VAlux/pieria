package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * Something a memory rests on, and whether it is still what a person accepted. A state other than {@code current} says
 * nothing about whether the memory is true.
 *
 * @param profile       the profile that owns the link; it can be reviewed only there
 * @param memory        an excerpt of the memory's text
 * @param state         {@code needs_review}, {@code source_missing}, {@code unknown} or {@code current}
 * @param reason        why, e.g. {@code changed}, {@code moved}, {@code missing} or {@code unchanged}
 * @param granularity   what was compared; a symbol without a fingerprint of its own is compared as its {@code file}
 * @param movedTo       where the target seems to have gone; a suggestion for {@code relink}
 * @param versionId     the link as shown, to send back with a review
 * @param observationId the target as shown, to send back with a review
 * @param checkedAt     when the target was last observed; null when it never was
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DependencyResponse(String id, String profile, String memoryId, String revisionId, String memory, String state,
                                 String reason, String granularity, Target target, Target movedTo, String versionId,
                                 String observationId, Instant linkedAt, Instant checkedAt) {

  /** @param ref opaque; it names the target in requests */
  public record Target(String ref, String kind, String label) {
  }

  /** {@code nextCursor} is null on the last page. No total is given. */
  public record Page(List<DependencyResponse> dependencies, @JsonInclude String nextCursor) {
  }

  public record Listing(List<DependencyResponse> dependencies) {
  }

  public record Targets(List<Target> targets) {
  }

  /** @param fingerprint what the target holds, to send back when accepting */
  public record Suggestion(String memoryId, String revisionId, String memory, Target target, String fingerprint) {
  }

  /** {@code nextCursor} is null on the last page. No total is given. */
  public record Suggestions(List<Suggestion> suggestions, @JsonInclude String nextCursor) {
  }

  /** {@code linked}, {@code exists} or {@code stale} for each item, in order. */
  public record Outcomes(List<String> outcomes) {
  }
}
