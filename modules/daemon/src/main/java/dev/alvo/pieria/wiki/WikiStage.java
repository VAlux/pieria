package dev.alvo.pieria.wiki;

import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.domain.profile.ProfileCount;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.tools.Vectors;
import dev.alvo.pieria.wiki.WikiData.ArticleHead;
import dev.alvo.pieria.wiki.WikiData.ClusterStat;
import dev.alvo.pieria.wiki.WikiData.EntityStat;
import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.Refreshed;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The wiki as a sleep stage: resolves the profile's subjects, has the model curate which candidates become topics
 * (asking only about those whose evidence moved), caps the pages at the budget, refreshes the outline, then writes
 * the Home article when it is stale and up to {@code articleLimit} stale or missing pages, highest prior first. It
 * stamps nothing and never fails the sleep: a curation that stops early keeps the decisions it has and reports why
 * in {@code stopped} unless the writing sets its own reason, a lost or timed-out model ends the writing with
 * {@code model-unavailable}, and any other failure of one article is counted and the next one is written.
 */
@Component
public class WikiStage {
  private static final Logger LOG = LoggerFactory.getLogger(WikiStage.class);
  static final String PHASE_SUBJECTS = "subjects";
  static final String PHASE_CURATION = "curation";
  static final String PHASE_OUTLINE = "outline";
  static final String PHASE_ARTICLES = "articles";
  private static final int RELATED = 5;
  private static final double NEAR = 0.3;
  private static final Comparator<Subject> BY_PRIOR =
    Comparator.comparingDouble(Subject::prior).reversed().thenComparing(Subject::id);
  private static final String INSUFFICIENT = "insufficient_evidence";
  private static final String INVALID = "invalid_article";
  private static final String TIMEOUT = "model_timeout";

  private final MemoryStore store;
  private final TopicCurator curator;
  private final OutlineService outlines;
  private final WikiArticleWriter writer;
  private final EffectiveConfigResolver config;
  /**
   * Articles whose model reply failed validation twice, at the signature they were written from. Held in memory
   * only: such a page goes to the end of the queue until its signature changes, so it cannot starve the rest.
   */
  private final Set<Failure> invalid = ConcurrentHashMap.newKeySet();

  private record Failure(String profileId, String subjectId, String signature) {}

  public WikiStage(MemoryStore store, TopicCurator curator, OutlineService outlines, WikiArticleWriter writer,
                   EffectiveConfigResolver config) {
    this.store = store;
    this.curator = curator;
    this.outlines = outlines;
    this.writer = writer;
    this.config = config;
  }

  /** What one run has done so far; read into a result however the run ends. */
  private static final class Tally {
    int subjects;
    int pages;
    int curated;
    String outline = "skipped";
    int written;
    int failed;
    /** Stale articles the limit left out, plus those queued but never reached. */
    int pending;
    String stopped;

    SleepResult.Wiki result() {
      return new SleepResult.Wiki(subjects, pages, curated, outline, written, failed, pending, stopped);
    }
  }

  /** Runs the stage for {@code profileId} as a sleep does: the outline is regenerated only when it must be. */
  public SleepResult.Wiki run(String profileId, int articleLimit, BooleanSupplier wake, IngestProgressListener lane) {
    return run(profileId, articleLimit, false, wake, lane);
  }

  /**
   * Runs the stage for {@code profileId}.
   *
   * @param forceOutline ask the model again about every curation candidate, and regenerate the outline with it even
   *     when the pages have not drifted
   * @param wake polled before each curation batch and each article; true ends curation, keeping the decisions
   *     saved so far, and ends the writing with the rest left pending
   * @param lane ticked through the phases {@code subjects}, {@code curation}, {@code outline} and {@code articles}
   */
  public SleepResult.Wiki run(String profileId, int articleLimit, boolean forceOutline, BooleanSupplier wake,
                              IngestProgressListener lane) {
    Tally tally = new Tally();
    try {
      build(profileId, articleLimit, forceOutline, wake, lane, tally);
    } catch (TaskCancelledException e) {
      tally.stopped = "cancelled";
    } catch (RuntimeException e) {
      // The stage runs after every memory is stamped, so nothing it does may fail the sleep.
      if (Thread.currentThread().isInterrupted()) {
        tally.stopped = "cancelled";
      } else {
        LOG.warn("wiki stage for profile={} failed: {}", profileId, e.toString());
        tally.stopped = "failed";
      }
    }
    return tally.result();
  }

  private void build(String profileId, int articleLimit, boolean forceOutline, BooleanSupplier wake,
                     IngestProgressListener lane, Tally tally) {
    WikiProperties cfg = config.resolve(profileId).wiki();
    String profileName = profileName(profileId);

    lane.onPhase(PHASE_SUBJECTS, 0, 1);
    record Inputs(List<EntityStat> entities, List<ClusterStat> clusters, List<Subject> previous,
                  Map<String, String> sessions, int eligible) {}
    TemporalSnapshot snapshot = store.temporalSnapshot(null, null);
    Inputs inputs = store.readWiki(w -> {
      List<EntityStat> entities = w.entityStats(profileId, snapshot);
      List<ClusterStat> clusters = w.clusterStats(profileId, snapshot);
      Set<String> memoryIds = new HashSet<>();
      entities.forEach(e -> memoryIds.addAll(e.memoryIds()));
      clusters.forEach(c -> memoryIds.addAll(c.memoryIds()));
      return new Inputs(entities, clusters, w.subjects(profileId), w.sessions(profileId, memoryIds),
        w.eligibleMemoryCount(profileId, snapshot));
    });
    List<Subject> resolved = SubjectResolver.resolve(profileId, inputs.entities(), inputs.clusters(),
      inputs.previous(), inputs.sessions(), inputs.eligible(), cfg.minPageSupport());
    tally.subjects = resolved.size();
    lane.onPhase(PHASE_SUBJECTS, 1, 1);

    lane.onPhase(PHASE_CURATION, 0, 1);
    List<Subject> candidates = candidates(resolved, cfg.minPageSupport(), cfg.curationCandidates());
    CandidateHints.Result hints = CandidateHints.load(store, profileId, candidates, snapshot);
    // A curation that stops early keeps the decisions it has and reports why, but never stops the writing: the
    // article loop finds out on its own whether the model is gone or the run should yield, and its reason wins.
    TopicCurator.Outcome outcome = curator.curate(profileId, profileName, candidates, hints.hints(), forceOutline,
      cfg, wake);
    tally.curated = outcome.asked();
    tally.stopped = outcome.stopped();
    Set<String> candidateIds = new TreeSet<>();
    candidates.forEach(c -> candidateIds.add(c.id()));
    // Identity stays raw: each subject keeps its own entity ids, so the next resolution gives it the same id.
    List<Subject> subjects = Curation.budget(Curation.apply(resolved, candidateIds, outcome.decisions()),
      inputs.eligible(), cfg.maxPages(), hints.centroids());
    Instant resolvedAt = Instant.now();
    store.writeWiki(w -> {
      w.replaceSubjects(profileId, subjects, resolvedAt);
      return null;
    });
    // Curation orders subjects by prior descending, then id, and so are the pages.
    List<Subject> pages = subjects.stream().filter(s -> s.state() == State.PAGE).toList();
    tally.pages = pages.size();
    lane.onPhase(PHASE_CURATION, 1, 1);

    lane.onPhase(PHASE_OUTLINE, 0, 1);
    Refreshed refreshed = outlines.refresh(profileId, profileName, pages, related(pages, hints.centroids()),
      forceOutline);
    tally.outline = refreshed.action();
    lane.onPhase(PHASE_OUTLINE, 1, 1);
    if (pages.isEmpty()) {
      return;
    }

    Map<String, String> signatures = new HashMap<>();
    pages.forEach(p -> signatures.put(p.id(), p.signature()));
    List<String> queue = queue(profileId, pages, refreshed, articleLimit, signatures, tally);
    for (int i = 0; i < queue.size(); i++) {
      String id = queue.get(i);
      String stopped = next(profileId, profileName, id, signatures.get(id), i, queue.size(), wake, lane, tally);
      if (stopped != null) {
        tally.stopped = stopped;
        tally.pending += queue.size() - i;
        return;
      }
    }
    lane.onPhase(PHASE_ARTICLES, queue.size(), queue.size());
  }

  /**
   * Home first when its signature moved, then the stale or missing pages in prior order, cut to
   * {@code articleLimit} (none at all, Home included, for 0); the stale pages the limit leaves out are counted as
   * pending. An article that last failed validation at its current signature goes after all the others.
   */
  private List<String> queue(String profileId, List<Subject> pages, Refreshed refreshed, int articleLimit,
                             Map<String, String> signatures, Tally tally) {
    Map<String, Subject> byId = new HashMap<>();
    pages.forEach(s -> byId.put(s.id(), s));
    String home = WikiArticleWriter.homeSignature(
      WikiArticleWriter.homePages(refreshed.outline().sections(), byId).values());
    signatures.put(WikiArticleWriter.HOME, home);
    // A failure is forgotten once its subject's signature moves on (or the subject is gone).
    invalid.removeIf(f -> f.profileId().equals(profileId) && !f.signature().equals(signatures.get(f.subjectId())));
    Map<String, ArticleHead> heads = store.readWiki(w -> w.articleHeads(profileId));
    List<String> stale = pages.stream().filter(p -> stale(heads, p.id(), p.signature())).map(Subject::id).toList();
    List<String> fresh = new ArrayList<>();
    List<String> failed = new ArrayList<>();
    stale.forEach(id -> (failedBefore(profileId, id, signatures.get(id)) ? failed : fresh).add(id));
    List<String> ordered = new ArrayList<>(fresh);
    ordered.addAll(failed);
    List<String> queue = new ArrayList<>();
    // A limit of zero resolves and outlines only; it leaves Home alone too.
    boolean homeStale = stale(heads, WikiArticleWriter.HOME, home) && articleLimit > 0;
    boolean homeFailed = failedBefore(profileId, WikiArticleWriter.HOME, home);
    if (homeStale && !homeFailed) {
      queue.add(WikiArticleWriter.HOME);
    }
    int taken = Math.min(articleLimit, ordered.size());
    queue.addAll(ordered.subList(0, taken));
    if (homeStale && homeFailed) {
      queue.add(WikiArticleWriter.HOME);
    }
    tally.pending = ordered.size() - taken;
    return queue;
  }

  private boolean failedBefore(String profileId, String subjectId, String signature) {
    return invalid.contains(new Failure(profileId, subjectId, signature));
  }

  /** Missing, suppressed or written from another signature. */
  private static boolean stale(Map<String, ArticleHead> heads, String subjectId, String signature) {
    ArticleHead head = heads.get(subjectId);
    return head == null || head.suppressed() || !head.subjectSignature().equals(signature);
  }

  /**
   * Ticks the lane, checks {@code wake}, then writes one article and counts how it ended. An article already
   * written from the same signature by a parallel write is skipped and not counted.
   *
   * @return why writing must stop, leaving this article and the rest pending, or null to go on; a model call that
   *     outlives {@code timeoutSeconds} stops the run as {@code model-unavailable}, since every later call would
   *     wait as long
   */
  private String next(String profileId, String profileName, String subjectId, String signature, int done, int total,
                      BooleanSupplier wake, IngestProgressListener lane, Tally tally) {
    try {
      lane.onPhase(PHASE_ARTICLES, done, total);
      if (wake.getAsBoolean()) {
        return "woke";
      }
      if (writer.write(profileId, profileName, subjectId, null, false).written()) {
        tally.written++;
      }
      invalid.remove(new Failure(profileId, subjectId, signature));
      return null;
    } catch (ModelUnavailableException e) {
      return "model-unavailable";
    } catch (WikiException e) {
      if (INSUFFICIENT.equals(e.getMessage())) {
        return null;
      }
      if (TIMEOUT.equals(e.getMessage())) {
        return "model-unavailable";
      }
      if (INVALID.equals(e.getMessage())) {
        invalid.add(new Failure(profileId, subjectId, signature));
      }
      return failed(profileId, subjectId, e, tally);
    } catch (TaskCancelledException e) {
      return "cancelled";
    } catch (RuntimeException e) {
      return failed(profileId, subjectId, e, tally);
    }
  }

  /** A failed article is counted and the run goes on, unless the failure was this thread being interrupted. */
  private static String failed(String profileId, String subjectId, RuntimeException e, Tally tally) {
    if (Thread.currentThread().isInterrupted()) {
      return "cancelled";
    }
    LOG.warn("wiki article {} for profile={} not written: {}", subjectId, profileId, e.toString());
    tally.failed++;
    return null;
  }

  /**
   * The curation candidates: subjects with at least {@code minPageSupport} memories (twice that for code), the
   * {@code limit} with the highest prior, ties by id.
   */
  static List<Subject> candidates(List<Subject> subjects, int minPageSupport, int limit) {
    return subjects.stream()
      .filter(s -> s.support() >= (s.kind() == Kind.CODE ? 2 * minPageSupport : minPageSupport))
      .sorted(BY_PRIOR).limit(Math.max(0, limit)).toList();
  }

  /**
   * For each page, up to {@value #RELATED} other pages whose centroid is closest to its own, at a cosine of at
   * least 0.3, best first and ties by id. A page without a centroid has none.
   */
  static Map<String, List<String>> related(List<Subject> pages, Map<String, float[]> centroids) {
    Map<String, List<String>> related = new LinkedHashMap<>();
    for (Subject page : pages) {
      float[] own = centroids.get(page.id());
      if (own == null) {
        related.put(page.id(), List.of());
        continue;
      }
      record Near(String id, double cosine) {}
      List<Near> near = new ArrayList<>();
      for (Subject other : pages) {
        float[] theirs = centroids.get(other.id());
        if (other.id().equals(page.id()) || theirs == null) continue;
        double cosine = Vectors.cosine(own, theirs);
        if (cosine >= NEAR) near.add(new Near(other.id(), cosine));
      }
      related.put(page.id(), near.stream()
        .sorted(Comparator.comparingDouble(Near::cosine).reversed().thenComparing(Near::id))
        .limit(RELATED).map(Near::id).toList());
    }
    return related;
  }

  /** Recall and the writer take profile names; a sleep knows only the id. */
  private String profileName(String profileId) {
    return store.listProfiles().stream().map(ProfileCount::profile).filter(p -> p.id().equals(profileId))
      .map(Profile::name).findFirst()
      .orElseThrow(() -> new IllegalStateException("no profile with id " + profileId));
  }
}
