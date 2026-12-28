package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.api.response.DependencyResponse;
import dev.alvo.pieria.domain.freshness.Dependency;

import java.util.List;

/** Maps the daemon's {@link Dependency} onto the wire {@link DependencyResponse}. */
public final class DependencyResponseConverter {

  private static final int EXCERPT = 300;

  private DependencyResponseConverter() {
  }

  public static DependencyResponse convert(Dependency dependency, String profile) {
    String text = dependency.claim().content().strip();
    return new DependencyResponse(dependency.id(), profile, dependency.claim().memoryId(), dependency.claim().revisionId(),
      text.length() <= EXCERPT ? text : text.substring(0, EXCERPT - 1) + "…", dependency.state().wire(),
      dependency.reason().wire(), dependency.granularity(), target(dependency.target()),
      dependency.movedTo() == null ? null : target(dependency.movedTo()), dependency.versionId(), dependency.observationId(),
      dependency.linkedAt(), dependency.checkedAt());
  }

  public static List<DependencyResponse> convert(List<Dependency> dependencies, String profile) {
    return dependencies.stream().map(dependency -> convert(dependency, profile)).toList();
  }

  public static DependencyResponse.Target target(Dependency.Target target) {
    return new DependencyResponse.Target(target.ref(), target.kind().wire(), target.label());
  }
}
