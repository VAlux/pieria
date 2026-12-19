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
 * @param wiki                what the wiki stage did, or {@link Wiki#SKIPPED}
 */
public record SleepResult(String runId, String trigger, Instant sleptAt, int memoriesSlept,
                          long neverSleptRemaining, boolean wokeEarly, Graph graph,
                          Contradictions contradictions, Clusters clusters, Wiki wiki) {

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

  /**
   * @param subjects every subject the stage resolved
   * @param pages    the subjects that are pages: the curated topics, within the page budget
   * @param curated  candidates sent to the model for a decision this run (those whose evidence moved since they
   *                 were decided, counted even when the call failed); 0 when every candidate kept its decision
   * @param outline  how the outline was refreshed: {@code model}, {@code fallback}, {@code kept}, or
   *                 {@code skipped} when the stage did not run
   * @param written  articles written, the Home article included; one a parallel write had already made
   *                 current is skipped and not counted
   * @param failed   articles whose write failed. One whose reply failed validation twice is queued after
   *                 every other stale article (remembered in memory only, until the daemon restarts) until its
   *                 subject's signature changes, so pages that always fail cannot starve the rest
   * @param pending  stale or missing articles left for a later run
   * @param stopped  why the stage stopped early: {@code model-unavailable} (the model is lost, or a curation or
   *                 article call outlived {@code timeout-seconds}, since every later call would wait as long),
   *                 {@code invalid-curation} (a curation batch and then its front half both failed validation),
   *                 {@code woke}, {@code cancelled}, {@code failed} (resolution, curation or the outline failed
   *                 unexpectedly), or null when it did not. A curation that stops early never stops the writing, so
   *                 its reason is reported even when articles were written, unless the writing stopped for a
   *                 reason of its own
   */
  public record Wiki(int subjects, int pages, int curated, String outline, int written, int failed, int pending,
                     String stopped) {
    public static final Wiki SKIPPED = new Wiki(0, 0, 0, "skipped", 0, 0, 0, null);
  }
}
