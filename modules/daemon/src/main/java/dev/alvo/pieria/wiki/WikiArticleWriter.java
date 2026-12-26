package dev.alvo.pieria.wiki;

import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.slots.ModelRoleOverride;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.usage.InferenceUsageAccumulator;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.Hash;
import dev.alvo.pieria.tools.Tokens;
import dev.alvo.pieria.wiki.WikiData.Article;
import dev.alvo.pieria.wiki.WikiData.ArticleInput;
import dev.alvo.pieria.wiki.WikiData.Conflict;
import dev.alvo.pieria.wiki.WikiData.EvidenceItem;
import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.LinkTarget;
import dev.alvo.pieria.wiki.WikiData.Outline;
import dev.alvo.pieria.wiki.WikiData.Section;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import dev.alvo.pieria.wiki.WikiData.VisibleMemory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Service;

/**
 * Writes one article (or the Home page) with one big-slot call, validated and repaired in Java. A reply that
 * fails validation is retried once. Writes are serialised daemon-wide because the big slot is a local model.
 */
@Service
public class WikiArticleWriter {
  /** The id under which the Home article is stored; it has no subject row. */
  public static final String HOME = "home";
  private static final int MIN_EVIDENCE = 2;
  private static final int MAX_LINKS = 50;
  private static final int MAX_GLOSSARY = 30;
  private static final Semaphore SERIAL = new Semaphore(1);
  private static final ExecutorService CALLS = Executors.newVirtualThreadPerTaskExecutor();

  private final MemoryStore store;
  private final ModelGateway model;
  private final EffectiveConfigResolver config;
  private final ArticleEvidence evidence;

  public WikiArticleWriter(MemoryStore store, ModelGateway model, EffectiveConfigResolver config,
                           ArticleEvidence evidence) {
    this.store = store;
    this.model = model;
    this.config = config;
    this.evidence = evidence;
  }

  /** What one write is made from: the model input, its prompt and the signature the article is stored under. */
  private record Plan(ArticleInput input, String prompt, String signature) {}

  /** The subject's current article, and whether this call wrote it ({@code false} when it was already current). */
  public record Outcome(Article article, boolean written) {}

  /**
   * Writes and stores the article for {@code subjectId}, or the Home article for {@code "home"}. {@code use}
   * forces a slot role for the call, null leaves the slot to choose. Unless {@code force} is set, a write that
   * finds, once it holds the daemon-wide write turn, an article already written from the same signature (by a
   * parallel build or write) stores nothing and returns that article.
   *
   * @throws WikiException 503 {@code interrupted} when the thread is interrupted while waiting for its turn or
   *     for the model
   */
  public Outcome write(String profileId, String profileName, String subjectId, SlotRole use, boolean force) {
    WikiProperties cfg = config.resolve(profileId).wiki();
    Plan plan = HOME.equals(subjectId) ? homePlan(profileId, profileName, cfg) : subjectPlan(profileId, profileName, subjectId, cfg);
    if (plan.input().evidence().size() < MIN_EVIDENCE) throw new WikiException(422, "insufficient_evidence");

    acquire();
    try {
      if (!force) {
        Article existing = store.readWiki(w -> Optional.ofNullable(w.articleHeads(profileId).get(subjectId))
          .filter(head -> head.current(plan.signature())).flatMap(_ -> w.currentArticle(profileId, subjectId))).orElse(null);
        if (existing != null) return new Outcome(existing, false);
      }
      var usage = new InferenceUsageAccumulator();
      String body = generate(plan, cfg, use, usage);
      Set<String> cited = ArticleValidator.citedRefs(body);
      List<EvidenceItem> used = plan.input().evidence().stream().filter(e -> cited.contains(e.ref())).toList();
      ServedBy served = usage.servedBy(Slot.BIG).stream().reduce((first, second) -> second).orElse(null);
      Article article = new Article(UUID.randomUUID().toString(), subjectId, body, used, plan.signature(), served,
        Instant.now());
      List<String> consulted = plan.input().evidence().stream().map(EvidenceItem::memoryId).filter(m -> m != null).toList();
      // Stored before the turn is released, so the next write in line sees it.
      store.writeWiki(w -> {
        w.saveArticle(profileId, article, consulted, plan.input().conflicts().stream().map(Conflict::versionId).toList());
        return null;
      });
      return new Outcome(article, true);
    } finally {
      SERIAL.release();
    }
  }

  /** Waits for the daemon-wide write turn; an interrupt ends the wait as a cancellation. */
  private static void acquire() {
    try {
      SERIAL.acquire();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new WikiException(503, "interrupted");
    }
  }

  private Plan subjectPlan(String profileId, String profileName, String subjectId, WikiProperties cfg) {
    record Context(Subject subject, List<LinkTarget> links, List<LinkTarget> glossary) {}
    Context context = store.readWiki(w -> {
      Subject subject = w.subject(profileId, subjectId).orElseThrow(() -> new WikiException(404, "subject_not_found"));
      Outline outline = w.outline(profileId).orElse(null);
      Map<String, Subject> byId = new LinkedHashMap<>();
      w.pages(profileId).forEach(s -> byId.put(s.id(), s));
      // Pages in the subject's own section come first, then the rest of the outline.
      List<String> ordered = new ArrayList<>();
      if (outline != null) {
        Section own = owner(outline.sections(), subjectId);
        if (own != null) ordered.addAll(own.subjectIds());
        flatten(outline.sections()).forEach(id -> {
          if (!ordered.contains(id)) ordered.add(id);
        });
      }
      List<LinkTarget> links = ordered.stream().filter(id -> !id.equals(subjectId) && byId.containsKey(id))
        .limit(MAX_LINKS).map(id -> new LinkTarget(id, byId.get(id).title())).toList();
      // Only this page's own glossary entries: the article may mention them, never another page's.
      List<LinkTarget> glossary = w.glossary(profileId, subjectId).stream()
        .limit(MAX_GLOSSARY).map(s -> new LinkTarget(s.id(), s.title())).toList();
      return new Context(subject, links, glossary);
    });
    ArticleInput input = evidence.gather(profileId, profileName, context.subject(), context.links(), context.glossary(), cfg);
    return new Plan(input, WikiPrompts.article(input), context.subject().signature());
  }

  private Plan homePlan(String profileId, String profileName, WikiProperties cfg) {
    record Context(List<Section> sections, Map<String, Subject> pages, List<EvidenceItem> evidence,
                   Map<String, String> pageRefs) {}
    TemporalSnapshot snapshot = store.temporalSnapshot(null, null);
    Context context = store.readWiki(w -> {
      Outline outline = w.outline(profileId).orElseThrow(() -> new WikiException(409, "no_outline"));
      Map<String, Subject> byId = new LinkedHashMap<>();
      w.pages(profileId).forEach(s -> byId.put(s.id(), s));
      Map<String, Subject> pages = homePages(outline.sections(), byId);
      List<EvidenceItem> items = new ArrayList<>();
      Map<String, String> pageRefs = new LinkedHashMap<>();
      Set<String> used = new LinkedHashSet<>();
      // Home says one sentence per page, which cannot state both sides of a dispute, so it draws on neither.
      List<String> all = pages.values().stream().flatMap(page -> page.memoryIds().stream()).distinct().toList();
      List<Dispute> disputes = w.disputes(profileId, all, snapshot);
      for (Subject page : pages.values()) {
        w.visible(profileId, page.memoryIds(), snapshot).stream()
          .sorted(Comparator.comparing(ArticleEvidence::statedTime, Comparator.nullsLast(Comparator.reverseOrder()))
            .thenComparing(v -> v.memory().id()))
          .filter(v -> !used.contains(v.memory().id()) && disputes.stream().noneMatch(d -> d.touches(v.memory().id())))
          .findFirst().ifPresent(v -> {
            used.add(v.memory().id());
            items.add(item(items.size() + 1, v));
            pageRefs.put(page.id(), items.getLast().ref());
          });
      }
      return new Context(outline.sections(), pages, items, pageRefs);
    });
    // Every item's content reaches the prompt verbatim, so dropping from the end until it fits is exact.
    int n = context.evidence().size();
    while (n > 0 && Tokens.estimate(WikiPrompts.home(profileName, context.sections(), context.pages(),
        context.evidence().subList(0, n), context.pageRefs())) > cfg.inputTokens()) {
      n--;
    }
    List<EvidenceItem> items = List.copyOf(context.evidence().subList(0, n));
    Subject home = new Subject(HOME, Kind.HOME, profileName, profileName, List.of(), null, List.of(), List.of(), List.of(), Set.of(),
      context.pages().size(), 0, 0, 0, State.PAGE, null, "");
    List<LinkTarget> links = context.pages().values().stream().map(p -> new LinkTarget(p.id(), p.title())).toList();
    ArticleInput input = new ArticleInput(home, items, List.of(), List.of(), List.of(), links, List.of(), cfg.outputTokens());
    return new Plan(input, WikiPrompts.home(profileName, context.sections(), context.pages(), items, context.pageRefs()),
      homeSignature(context.pages().values()));
  }

  private static EvidenceItem item(int n, VisibleMemory v) {
    return new EvidenceItem("E" + n, v.memory().id(), v.memory().content(), v.memory().type().wire(), "direct",
      WikiData.Validity.of(v.validity()), MemoryOrigins.parse(v.memory().payload()).orElse(null));
  }

  /** One call, retried once if its reply fails validation; the model is never called inside storage. */
  private String generate(Plan plan, WikiProperties cfg, SlotRole use, InferenceUsageAccumulator usage) {
    WikiException last = null;
    for (int attempt = 0; attempt < 2; attempt++) {
      String raw = call(plan.prompt(), cfg, use, usage);
      try {
        return ArticleValidator.clean(raw, plan.input());
      } catch (WikiException e) {
        last = e;
      }
    }
    throw last;
  }

  private String call(String prompt, WikiProperties cfg, SlotRole use, InferenceUsageAccumulator usage) {
    Future<String> call = CALLS.submit(() -> {
      // Both bindings are thread-local, so they are made on the thread that calls the model.
      try (var ignored = InferenceUsageSink.bind(usage); var role = use == null ? null : ModelRoleOverride.force(use)) {
        return model.writeWikiArticle(prompt, cfg.outputTokens());
      }
    });
    try {
      return call.get(cfg.timeoutSeconds(), TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      call.cancel(true);
      throw new WikiException(504, "model_timeout");
    } catch (InterruptedException e) {
      call.cancel(true);
      Thread.currentThread().interrupt();
      throw new WikiException(503, "interrupted");
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException runtime) throw runtime;
      throw new IllegalStateException(e.getCause());
    }
  }

  /** The outline's pages that exist among {@code subjects} (the page subjects), each once, in outline order. */
  static Map<String, Subject> homePages(List<Section> sections, Map<String, Subject> subjects) {
    Map<String, Subject> pages = new LinkedHashMap<>();
    for (String id : flatten(sections)) {
      Subject subject = subjects.get(id);
      if (subject != null) pages.putIfAbsent(id, subject);
    }
    return pages;
  }

  /**
   * The signature the Home article is written from: each of {@link #homePages} in order, by id and subject
   * signature. Home is stale exactly when this differs from its stored article's.
   */
  static String homeSignature(Collection<Subject> pages) {
    List<String> parts = new ArrayList<>();
    for (Subject page : pages) {
      parts.add(page.id());
      parts.add(page.signature());
    }
    return Hash.hash128(parts.toArray(String[]::new));
  }

  /** Page ids in outline order: a section's own pages, then its sub-sections. */
  static List<String> flatten(List<Section> sections) {
    List<String> out = new ArrayList<>();
    for (Section s : sections) {
      out.addAll(s.subjectIds());
      out.addAll(flatten(s.sections()));
    }
    return out;
  }

  private static Section owner(List<Section> sections, String subjectId) {
    for (Section s : sections) {
      if (s.subjectIds().contains(subjectId)) return s;
      Section inner = owner(s.sections(), subjectId);
      if (inner != null) return inner;
    }
    return null;
  }
}
