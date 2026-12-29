package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.api.request.DependencyBulkRequest;
import dev.alvo.pieria.api.response.DependencyResponse;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.freshness.FreshnessService;

import java.util.List;
import java.util.function.Function;

/** Maps the daemon's {@link Dependency} onto the wire {@link DependencyResponse}. */
public final class DependencyResponseConverter {

  private static final int EXCERPT = 300;

  private DependencyResponseConverter() {
  }

  public static DependencyResponse convert(Dependency dependency, String profile) {
    return new DependencyResponse(dependency.id(), profile, dependency.claim().memoryId(), dependency.claim().revisionId(),
      excerpt(dependency.claim().content()), dependency.state().wire(),
      dependency.reason().wire(), dependency.granularity(), target(dependency.target()),
      dependency.movedTo() == null ? null : target(dependency.movedTo()), dependency.versionId(), dependency.observationId(),
      dependency.linkedAt(), dependency.checkedAt());
  }

  public static List<DependencyResponse> convert(List<Dependency> dependencies, String profile) {
    return dependencies.stream().map(dependency -> convert(dependency, profile)).toList();
  }

  /** The changed ones among {@code dependencies}, or null when there are none, which leaves the field out. */
  public static List<DependencyResponse> affected(List<Dependency> dependencies, Function<Dependency, String> profile) {
    var affected = dependencies.stream().filter(d -> d.state().affected()).map(d -> convert(d, profile.apply(d))).toList();
    return affected.isEmpty() ? null : affected;
  }

  public static DependencyResponse.Suggestions convert(FreshnessService.Suggestions page) {
    return new DependencyResponse.Suggestions(page.items().stream().map(s -> new DependencyResponse.Suggestion(s.memoryId(),
      s.revisionId(), excerpt(s.content()), target(s.target()), s.fingerprint())).toList(), page.nextCursor());
  }

  public static List<Dependency.Request> requests(DependencyBulkRequest request) {
    return request.items().stream()
      .map(item -> new Dependency.Request(item.revisionId(), Dependency.Target.fromRef(item.target()), item.fingerprint())).toList();
  }

  private static String excerpt(String content) {
    String text = content.strip();
    return text.length() <= EXCERPT ? text : text.substring(0, EXCERPT - 1) + "…";
  }

  public static DependencyResponse.Target target(Dependency.Target target) {
    return new DependencyResponse.Target(target.ref(), target.kind().wire(), target.label());
  }
}
