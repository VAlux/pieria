package dev.alvo.pieria.wiki;

import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.api.response.WikiResponse.TaskStarted;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.error.NoFallbackException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.model.slots.ModelSlots;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.task.TaskLane;
import dev.alvo.pieria.task.TaskProgress;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskStatus;
import dev.alvo.pieria.wiki.WikiData.Article;
import dev.alvo.pieria.wiki.WikiData.Outline;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Starts the wiki's two kinds of task: {@code wiki-build} runs the sleep's wiki stage now, and
 * {@code wiki-write} writes one page. Each is one task at a time per profile (builds) or per profile and
 * subject (writes); asking again while it runs returns the running task.
 */
@Service
public class WikiBuildService {
  public static final String BUILD = "wiki-build";
  public static final String WRITE = "wiki-write";
  static final int MAX_ARTICLES = 500;

  private record Key(String profileId, String subjectId) {}

  private final MemoryStore store;
  private final EffectiveConfigResolver config;
  private final WikiStage stage;
  private final WikiArticleWriter writer;
  private final TaskRegistry tasks;
  private final ModelSlots slots;
  private final Map<String, UUID> builds = new ConcurrentHashMap<>();
  private final Map<Key, UUID> writes = new ConcurrentHashMap<>();

  public WikiBuildService(MemoryStore store, EffectiveConfigResolver config, WikiStage stage,
                          WikiArticleWriter writer, TaskRegistry tasks, ModelSlots slots) {
    this.store = store;
    this.config = config;
    this.stage = stage;
    this.writer = writer;
    this.tasks = tasks;
    this.slots = slots;
  }

  /**
   * Runs the wiki stage for the profile as a task.
   *
   * @param articles how many stale or missing articles to write; null means the profile's
   *                 {@code articles-per-run}, 0 resolves subjects and the outline only
   * @param force    ask the model again about every curation candidate, and regenerate the outline with it even
   *                 when the pages have not drifted
   * @throws WikiException 400 {@code invalid_articles} outside 0 to 500; 409 {@code wiki_disabled}
   */
  public synchronized TaskStarted start(String name, Integer articles, boolean force) {
    Profile profile = profile(name);
    if (articles != null && (articles < 0 || articles > MAX_ARTICLES)) {
      throw new WikiException(400, "invalid_articles");
    }
    WikiProperties cfg = enabled(profile);
    int limit = articles == null ? cfg.articlesPerRun() : articles;
    UUID running = builds.get(profile.id());
    if (running != null && isRunning(running)) {
      return new TaskStarted(running, true);
    }
    UUID id = tasks.submit(BUILD, name, progress -> {
      TaskLane lane = progress.lane("wiki");
      SleepResult.Wiki result = stage.run(profile.id(), limit, force, () -> {
        progress.checkCancelled();
        return false;
      }, lane);
      lane.complete();
      return JsonNodeFactory.instance.objectNode().put("subjects", result.subjects()).put("pages", result.pages())
        .put("curated", result.curated()).put("outline", result.outline()).put("written", result.written()).put("failed", result.failed())
        .put("pending", result.pending()).put("stopped", result.stopped());
    });
    builds.put(profile.id(), id);
    return new TaskStarted(id, false);
  }

  /**
   * Writes one page (or {@code home}) as a task, then rewrites Home if its signature has moved since it was
   * written.
   *
   * @param use null, {@code primary} or {@code fallback}
   * @throws WikiException 400 {@code invalid_use}; 404 {@code subject_not_found}; 409 {@code wiki_disabled},
   *     {@code not_a_page} for a glossary or hidden subject, or {@code no_outline} for Home before any outline
   * @throws NoFallbackException when {@code use} is {@code fallback} and the big slot has none
   */
  public synchronized TaskStarted write(String name, String subjectId, String use) {
    Profile profile = profile(name);
    enabled(profile);
    SlotRole role = role(use);
    if (WikiArticleWriter.HOME.equals(subjectId)) {
      if (store.readWiki(w -> w.outline(profile.id())).isEmpty()) throw new WikiException(409, "no_outline");
    } else {
      Subject subject = store.readWiki(w -> w.subject(profile.id(), subjectId))
        .orElseThrow(() -> new WikiException(404, "subject_not_found"));
      // A glossary or hidden subject has no page to show an article on.
      if (subject.state() != WikiData.State.PAGE) throw new WikiException(409, "not_a_page");
    }
    Key key = new Key(profile.id(), subjectId);
    UUID running = writes.get(key);
    if (running != null && isRunning(running)) {
      return new TaskStarted(running, true);
    }
    UUID id = tasks.submit(WRITE, name, progress -> {
      TaskLane lane = progress.lane("article");
      lane.onPhase("writing", 0, 1);
      // An explicit write always writes, even over an article that is already current.
      Article article = writer.write(profile.id(), name, subjectId, role, true).article();
      String home = WikiArticleWriter.HOME.equals(subjectId) ? "written" : refreshHome(profile, progress, role);
      lane.complete();
      return JsonNodeFactory.instance.objectNode().put("subjectId", subjectId).put("articleId", article.id())
        .put("home", home);
    });
    writes.put(key, id);
    return new TaskStarted(id, false);
  }

  /** The subject ids a write task is running for in the profile. */
  public Set<String> writing(String profileId) {
    Set<String> ids = new TreeSet<>();
    writes.forEach((key, task) -> {
      if (key.profileId().equals(profileId) && isRunning(task)) ids.add(key.subjectId());
    });
    return ids;
  }

  /** Whether a build task is running for the profile. */
  public boolean building(String profileId) {
    UUID running = builds.get(profileId);
    return running != null && isRunning(running);
  }

  /** Home is rewritten only when it exists and its pages have changed since; a failure leaves the page written. */
  private String refreshHome(Profile profile, TaskProgress progress, SlotRole role) {
    progress.checkCancelled();
    record Home(Article current, String signature) {}
    Home home = store.readWiki(w -> {
      Outline outline = w.outline(profile.id()).orElse(null);
      if (outline == null) return new Home(null, null);
      Map<String, Subject> byId = new HashMap<>();
      w.pages(profile.id()).forEach(s -> byId.put(s.id(), s));
      String signature = WikiArticleWriter.homeSignature(
        WikiArticleWriter.homePages(outline.sections(), byId).values());
      return new Home(w.currentArticle(profile.id(), WikiArticleWriter.HOME).orElse(null), signature);
    });
    if (home.current() == null || home.current().subjectSignature().equals(home.signature())) {
      return "current";
    }
    try {
      writer.write(profile.id(), profile.name(), WikiArticleWriter.HOME, role, false);
      return "written";
    } catch (TaskCancelledException e) {
      throw e;
    } catch (RuntimeException e) {
      return "failed";
    }
  }

  private boolean isRunning(UUID task) {
    return tasks.find(task).map(s -> s.status() == TaskStatus.RUNNING).orElse(false);
  }

  private Profile profile(String name) {
    return store.findProfile(name).orElseThrow(() -> NotFoundException.profile(name));
  }

  private WikiProperties enabled(Profile profile) {
    WikiProperties cfg = config.resolve(profile.id()).wiki();
    if (!cfg.enabled()) throw new WikiException(409, "wiki_disabled");
    return cfg;
  }

  private SlotRole role(String use) {
    if (use == null) return null;
    if (!List.of("primary", "fallback").contains(use)) throw new WikiException(400, "invalid_use");
    SlotRole role = SlotRole.fromWire(use);
    if (role == SlotRole.FALLBACK && slots.snapshot(Slot.BIG).fallback() == null) {
      throw new NoFallbackException(Slot.BIG.wire());
    }
    return role;
  }
}
