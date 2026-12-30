package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * What clients did with one space's memories. Reports are voluntary, and none of this says that a memory was right.
 *
 * @param since   when the space began to collect; absent while collection is off
 * @param dropped events lost to a failed or overloaded write since the daemon started
 * @param totals  one entry for people and one for agents, if there is any
 * @param cohorts the same by delivery day and client
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UsageResponse(boolean enabled, Instant since, int days, long dropped, List<Total> totals, List<Cohort> cohorts,
                            List<Version> versions, boolean versionsTruncated) {

  /**
   * Counts of unique pairs of a run and a memory version. A rate divides only by the runs that could have reported.
   *
   * @param partial          deliveries that held only a part of the memory
   * @param opened           deliveries whose recipient then opened a piece of the memory
   * @param mentionReporting deliveries to clients that report mentions
   * @param applyReporting   deliveries to clients that report use
   * @param inspected        openings without a tracked delivery before; in no rate
   */
  public record Counts(int delivered, int partial, int opened, int mentionReporting, int mentioned, int applyReporting,
                       int applied, int inspected) {
    public static final Counts NONE = new Counts(0, 0, 0, 0, 0, 0, 0, 0);

    public Counts plus(Counts o) {
      return new Counts(delivered + o.delivered, partial + o.partial, opened + o.opened, mentionReporting + o.mentionReporting,
        mentioned + o.mentioned, applyReporting + o.applyReporting, applied + o.applied, inspected + o.inspected);
    }
  }

  /** @param actor {@code person} or {@code agent} */
  public record Total(String actor, Counts counts) {
  }

  public record Cohort(String day, String client, String actor, Counts counts) {
  }

  /** @param current false once the memory was corrected or ended; the new version starts from zero */
  public record Version(String memoryId, String revisionId, String excerpt, boolean current, String actor, Counts counts) {
  }
}
