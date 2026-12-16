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
import dev.alvo.pieria.wiki.WikiData.ArticleHead;
import dev.alvo.pieria.wiki.WikiData.ClusterStat;
import dev.alvo.pieria.wiki.WikiData.EntityStat;
import dev.alvo.pieria.wiki.WikiData.Refreshed;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The wiki as a sleep stage: resolves the profile's subjects, refreshes the outline, then writes the Home
 * article when it is stale and up to {@code articleLimit} stale or missing pages, most central first. It
 * stamps nothing and never fails the sleep: a lost model ends the writing with {@code model-unavailable},
 * and any other failure of one article is counted and the next one is written.
 */
@Component
public class WikiStage {
  private static final Logger LOG = LoggerFactory.getLogger(WikiStage.class);
  static final String PHASE_SUBJECTS = "subjects";
  static final String PHASE_OUTLINE = "outline";
  static final String PHASE_ARTICLES = "articles";
  private static final int RELATED = 5;
  private static final String INSUFFICIENT = "insufficient_evidence";

  private final MemoryStore store;
  private final OutlineService outlines;
  private final WikiArticleWriter writer;
  private final EffectiveConfigResolver config;

  public WikiStage(MemoryStore store, OutlineService outlines, WikiArticleWriter writer,
                   EffectiveConfigResolver config) {
    this.store = store;
    this.outlines = outlines;
    this.writer = writer;
    this.config = config;
  }

  /** What one run has done so far; read into a result however the run ends. */
  private static final class Tally {
    int subjects;
    int pages;
    String outline = "skipped";
    int written;
    int failed;
    /** Stale articles the limit left out, plus those queued but never reached. */
    int pending;
    String stopped;

    SleepResult.Wiki result() {
      return new SleepResult.Wiki(subjects, pages, outline, written, failed, pending, stopped);
    }
  }

  /** Runs the stage for {@code profileId} as a sleep does: the outline is regenerated only when it must be. */
  public SleepResult.Wiki run(String profileId, int articleLimit, BooleanSupplier wake, IngestProgressListener lane) {
    return run(profileId, articleLimit, false, wake, lane);
  }

  /**
   * Runs the stage for {@code profileId}.
   *
   * @param forceOutline regenerate the outline with the model even when the pages have not drifted
   * @param wake polled before each article; true ends the run with the rest left pending
   * @param lane ticked through the phases {@code subjects}, {@code outline} and {@code articles}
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
    record Inputs(List<EntityStat> entities, List<ClusterStat> clusters, List<Subject> previous) {}
    TemporalSnapshot snapshot = store.temporalSnapshot(null, null);
    Inputs inputs = store.readWiki(w -> new Inputs(w.entityStats(profileId, snapshot),
      w.clusterStats(profileId, snapshot), w.subjects(profileId)));
    List<Subject> subjects = SubjectResolver.resolve(profileId, inputs.entities(), inputs.clusters(),
      inputs.previous(), cfg.minPageSupport(), cfg.maxPages());
    Instant resolvedAt = Instant.now();
    store.writeWiki(w -> {
      w.replaceSubjects(profileId, subjects, resolvedAt);
      return null;
    });
    // Resolution orders subjects by centrality descending, then id, and so are the pages.
    List<Subject> pages = subjects.stream().filter(s -> s.state() == State.PAGE).toList();
    tally.subjects = subjects.size();
    tally.pages = pages.size();
    lane.onPhase(PHASE_SUBJECTS, 1, 1);

    lane.onPhase(PHASE_OUTLINE, 0, 1);
    Refreshed refreshed = outlines.refresh(profileId, profileName, pages, related(pages), forceOutline);
    tally.outline = refreshed.action();
    lane.onPhase(PHASE_OUTLINE, 1, 1);
    if (pages.isEmpty()) {
      return;
    }

    List<String> queue = queue(profileId, pages, refreshed, articleLimit, tally);
    for (int i = 0; i < queue.size(); i++) {
      tally.stopped = next(profileId, profileName, queue.get(i), i, queue.size(), wake, lane, tally);
      if (tally.stopped != null) {
        tally.pending += queue.size() - i;
        return;
      }
    }
    lane.onPhase(PHASE_ARTICLES, queue.size(), queue.size());
  }

  /**
   * Home first when its signature moved, then the stale or missing pages in centrality order, cut to
   * {@code articleLimit} (none at all, Home included, for 0); the stale pages the limit leaves out are counted as pending.
   */
  private List<String> queue(String profileId, List<Subject> pages, Refreshed refreshed,
                             int articleLimit, Tally tally) {
    Map<String, Subject> byId = new HashMap<>();
    pages.forEach(s -> byId.put(s.id(), s));
    String home = WikiArticleWriter.homeSignature(
      WikiArticleWriter.homePages(refreshed.outline().sections(), byId).values());
    Map<String, ArticleHead> heads = store.readWiki(w -> w.articleHeads(profileId));
    record Current(boolean homeStale, List<String> stalePages) {}
    Current current = new Current(stale(heads, WikiArticleWriter.HOME, home),
      pages.stream().filter(p -> stale(heads, p.id(), p.signature())).map(Subject::id).toList());
    List<String> queue = new ArrayList<>();
    // A limit of zero resolves and outlines only; it leaves Home alone too.
    if (current.homeStale() && articleLimit > 0) {
      queue.add(WikiArticleWriter.HOME);
    }
    int taken = Math.min(articleLimit, current.stalePages().size());
    queue.addAll(current.stalePages().subList(0, taken));
    tally.pending = current.stalePages().size() - taken;
    return queue;
  }

  /** Missing, suppressed or written from another signature. */
  private static boolean stale(Map<String, ArticleHead> heads, String subjectId, String signature) {
    ArticleHead head = heads.get(subjectId);
    return head == null || head.suppressed() || !head.subjectSignature().equals(signature);
  }

  /**
   * Ticks the lane, checks {@code wake}, then writes one article and counts how it ended.
   *
   * @return why writing must stop, leaving this article and the rest pending, or null to go on
   */
  private String next(String profileId, String profileName, String subjectId, int done, int total,
                      BooleanSupplier wake, IngestProgressListener lane, Tally tally) {
    try {
      lane.onPhase(PHASE_ARTICLES, done, total);
      if (wake.getAsBoolean()) {
        return "woke";
      }
      writer.write(profileId, profileName, subjectId, null);
      tally.written++;
      return null;
    } catch (ModelUnavailableException e) {
      return "model-unavailable";
    } catch (WikiException e) {
      if (INSUFFICIENT.equals(e.getMessage())) {
        return null;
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
   * For each page, the {@value #RELATED} other pages sharing the most memories with it, then by id.
   */
  static Map<String, List<String>> related(List<Subject> pages) {
    Map<String, List<String>> byMemory = new HashMap<>();
    for (Subject page : pages) {
      page.memoryIds().forEach(m -> byMemory.computeIfAbsent(m, k -> new ArrayList<>()).add(page.id()));
    }
    Map<String, List<String>> related = new LinkedHashMap<>();
    for (Subject page : pages) {
      Map<String, Integer> shared = new HashMap<>();
      for (String memory : page.memoryIds()) {
        for (String other : byMemory.get(memory)) {
          if (!other.equals(page.id())) shared.merge(other, 1, Integer::sum);
        }
      }
      related.put(page.id(), shared.entrySet().stream()
        .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
          .thenComparing(Map.Entry.comparingByKey()))
        .limit(RELATED).map(Map.Entry::getKey).toList());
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
