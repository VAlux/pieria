package dev.alvo.pieria.api.response;

import java.time.Instant;

/**
 * What one sleep run did to a profile's never-slept memories.
 *
 * @param runId               the run that produced this result
 * @param trigger             the wire form of what started it ({@code "auto"} or {@code "manual"})
 * @param sleptAt             the stamp every memory of this run received
 * @param memoriesSlept       memories stamped by this run
 * @param neverSleptRemaining memories of the profile that still have not slept
 * @param wokeEarly           whether an automatic run stopped at a chunk boundary because the daemon got busy
 * @param graph               graph adoption totals
 * @param contradictions      contradiction check totals
 * @param clusters            the cluster run that followed, if any
 */
public record SleepResult(String runId, String trigger, Instant sleptAt, int memoriesSlept,
                          long neverSleptRemaining, boolean wokeEarly, Graph graph,
                          Contradictions contradictions, Clusters clusters) {

  /**
   * @param scanned  memories that needed adoption
   * @param adopted  memories that gained at least one entity or edge
   * @param entities entities added
   * @param edges    edges added
   */
  public record Graph(int scanned, int adopted, int entities, int edges) {
    public static final Graph NONE = new Graph(0, 0, 0, 0);
  }

  /**
   * @param checked   eligible memories compared against older facts
   * @param replaced  confirmed replacements applied
   * @param corrected confirmed corrections applied
   */
  public record Contradictions(int checked, int replaced, int corrected) {
    public static final Contradictions NONE = new Contradictions(0, 0, 0);
  }

  /**
   * @param runId        the cluster run the sleep started or joined; null when the stage was skipped
   * @param state        that run's state when following ended; null when the stage was skipped
   * @param stillRunning whether the cluster run had not finished when following ended
   */
  public record Clusters(String runId, String state, boolean stillRunning) {
    public static final Clusters SKIPPED = new Clusters(null, null, false);
  }
}
