package dev.alvo.pieria.freshness;

import dev.alvo.pieria.dispute.DisputeText;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.freshness.Dependency.Reason;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** What recall and context say about changed dependencies, so that both warn about the same things in the same words. */
public final class DependencyText {

  /** How many changed dependencies of one memory are named; the rest are counted. */
  public static final int NAMED = 3;

  private DependencyText() {
  }

  /** What the memory rests on that a person should look at again, worst first. The memory itself may still be true. */
  public static List<Dependency> affected(String memoryId, List<Dependency> dependencies) {
    return dependencies.stream().filter(d -> d.claim().memoryId().equals(memoryId) && d.state().affected())
      .sorted(Comparator.comparing(Dependency::state)).toList();
  }

  /** The target's name is quoted, so it reads as data. */
  public static String line(Dependency d) {
    return "! Needs review: it depends on " + d.target().noun() + " " + DisputeText.quote(d.target().label()) + ", which "
      + d.reason().phrase() + " (checked " + d.checkedAt().atZone(ZoneOffset.UTC).toLocalDate() + "). It may still be true.";
  }

  public static String more(int count) {
    return "! And " + count + " more of what it depends on.";
  }

  /** The lines for one memory's {@link #affected} dependencies. */
  public static List<String> lines(List<Dependency> affected) {
    var lines = new ArrayList<>(affected.stream().limit(NAMED).map(DependencyText::line).toList());
    if (affected.size() > NAMED) lines.add(more(affected.size() - NAMED));
    return lines;
  }

  /** The snapshot's limitations, and that of a past date for which a target has no observation. */
  public static List<String> limitations(TemporalSnapshot snapshot, List<Dependency> dependencies) {
    var limitations = new ArrayList<>(snapshot.limitations());
    if (dependencies.stream().anyMatch(d -> d.reason() == Reason.HISTORY)) {
      limitations.add("What some of these memories depend on cannot be checked for that date.");
    }
    return List.copyOf(limitations);
  }
}
