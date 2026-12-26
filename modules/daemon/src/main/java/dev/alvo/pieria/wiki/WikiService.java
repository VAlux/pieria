package dev.alvo.pieria.wiki;

import dev.alvo.pieria.api.conversion.ConflictResponseConverter;
import dev.alvo.pieria.api.response.ConflictResponse.Notice;
import dev.alvo.pieria.api.response.GeneratedBy;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.api.response.WikiCurationResponse;
import dev.alvo.pieria.api.response.WikiResponse.Card;
import dev.alvo.pieria.api.response.WikiResponse.Citation;
import dev.alvo.pieria.api.response.WikiResponse.Overview;
import dev.alvo.pieria.api.response.WikiResponse.Page;
import dev.alvo.pieria.api.response.WikiResponse.Section;
import dev.alvo.pieria.api.response.WikiResponse.Status;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.FtsQuery;
import dev.alvo.pieria.wiki.WikiData.Article;
import dev.alvo.pieria.wiki.WikiData.ArticleHead;
import dev.alvo.pieria.wiki.WikiData.Decision;
import dev.alvo.pieria.wiki.WikiData.EvidenceItem;
import dev.alvo.pieria.wiki.WikiData.Outline;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import dev.alvo.pieria.wiki.WikiData.VisibleMemory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Reads the wiki for the console: the outline with page cards, the counts, one page with its citations, and
 * search. Every read sees one snapshot of the subjects, the outline and the current articles.
 */
@Service
public class WikiService {
  static final int DEFAULT_SEARCH_LIMIT = 20;
  static final int MAX_SEARCH_LIMIT = 50;
  static final int MAX_QUERY = 1000;
  private static final int RRF_K = 60;
  private static final int POOL = 100;
  private static final int EXCERPT = 300;
  private static final int RELATED = 5;
  private static final String CURRENT = "current";
  private static final String STALE = "stale";
  private static final String ABSENT = "absent";
  private static final String WRITING = "writing";

  private final MemoryStore store;
  private final EffectiveConfigResolver config;
  private final WikiBuildService builds;

  public WikiService(MemoryStore store, EffectiveConfigResolver config, WikiBuildService builds) {
    this.store = store;
    this.config = config;
    this.builds = builds;
  }

  /**
   * What one read sees: the page subjects, the outline and the newest unsuppressed article of each subject that
   * has one.
   */
  private record View(Profile profile, Map<String, Subject> pages, Outline outline, Map<String, ArticleHead> articles,
                      Set<String> writing, boolean building) {

    Card card(Subject s) {
      return card(s.id(), s.title(), s.kind().wire(), s.support(), s.signature());
    }

    Card home() {
      List<Subject> homePages = outline == null ? List.of()
        : WikiArticleWriter.homePages(outline.sections(), pages).values().stream().toList();
      String signature = outline == null ? null : WikiArticleWriter.homeSignature(homePages);
      return card(WikiArticleWriter.HOME, "Home", "home", homePages.size(), signature);
    }

    private Card card(String id, String title, String kind, int support, String signature) {
      ArticleHead article = articles.get(id);
      String state = articleState(article, signature);
      if (writing.contains(id) || building && !CURRENT.equals(state)) state = WRITING;
      GeneratedBy by = article == null || article.generatedBy() == null ? null : article.generatedBy().toGeneratedBy();
      return new Card(id, title, kind, support, state, by);
    }
  }

  private static String articleState(ArticleHead article, String signature) {
    return article == null ? ABSENT : article.current(signature) ? CURRENT : STALE;
  }

  public Overview overview(String name) {
    Profile profile = profile(name);
    if (!enabled(profile)) return new Overview(false, null, List.of(), null);
    View view = store.readWiki(w -> view(w, profile));
    List<Section> sections = view.outline() == null ? List.of() : sections(view.outline().sections(), view);
    return new Overview(true, view.home(), sections, view.outline() == null ? null : view.outline().source());
  }

  /** Counts read in SQL: no membership and no article body or evidence is loaded. */
  public Status status(String name) {
    Profile profile = profile(name);
    if (!enabled(profile)) return new Status(false, null, 0, 0, 0, 0, 0, 0, null, List.of());
    record Read(Map<State, Integer> counts, Map<String, String> pages, Map<String, ArticleHead> articles,
                Outline outline, java.time.Instant resolvedAt) {}
    Read read = store.readWiki(w -> new Read(w.stateCounts(profile.id()), w.pageSignatures(profile.id()),
      current(w.articleHeads(profile.id())), w.outline(profile.id()).orElse(null), w.resolvedAt(profile.id())));
    // Counts follow what each article is, not whether a task is running for it.
    Map<String, Long> states = read.pages().entrySet().stream()
      .collect(Collectors.groupingBy(e -> articleState(read.articles().get(e.getKey()), e.getValue()), Collectors.counting()));
    int subjects = read.counts().values().stream().mapToInt(Integer::intValue).sum();
    return new Status(true, read.resolvedAt(), subjects, read.counts().getOrDefault(State.PAGE, 0),
      read.counts().getOrDefault(State.GLOSSARY, 0),
      states.getOrDefault(CURRENT, 0L).intValue(), states.getOrDefault(STALE, 0L).intValue(),
      states.getOrDefault(ABSENT, 0L).intValue(), read.outline() == null ? null : read.outline().source(),
      List.copyOf(builds.writing(profile.id())));
  }

  /**
   * One page, the Home page or a glossary entry. A glossary or hidden subject, and a page not yet written, have
   * no body.
   *
   * @throws WikiException 404 {@code subject_not_found}
   */
  public Page page(String name, String id) {
    Profile profile = profile(name);
    if (!enabled(profile)) throw new WikiException(404, "subject_not_found");
    boolean home = WikiArticleWriter.HOME.equals(id);
    record Read(View view, Subject subject, Article article, List<Citation> citations, Subject parent,
                List<Subject> glossary, List<Notice> conflicts) {}
    TemporalSnapshot now = store.temporalSnapshot(null, null);
    Read read = store.readWiki(w -> {
      Subject subject = home ? null : w.subject(profile.id(), id).orElse(null);
      if (subject == null && !home) return null;
      Subject parent = subject == null || subject.parentId() == null ? null
        : w.subject(profile.id(), subject.parentId()).orElse(null);
      List<Subject> glossary = home ? List.of() : w.glossary(profile.id(), id);
      Article article = w.currentArticle(profile.id(), id).orElse(null);
      List<Citation> citations = article == null ? List.of() : citations(w, profile.id(), article, now);
      List<Notice> conflicts = article == null ? null
        : ConflictResponseConverter.notices(w.articleDisputes(profile.id(), article.id()), _ -> profile.name());
      return new Read(view(w, profile), subject, article, citations, parent, glossary, conflicts);
    });
    if (read == null) throw new WikiException(404, "subject_not_found");
    View view = read.view();
    Article article = read.article();
    List<Citation> citations = read.citations();
    String body = article == null ? null : article.body();
    var written = article == null ? null : article.createdAt();
    if (home) {
      return new Page(view.home(), State.PAGE.wire(), List.of(), body, written, citations, null, List.of(), List.of(), outsideSources(citations), read.conflicts());
    }
    Subject subject = read.subject();
    Card parent = read.parent() == null ? null : view.card(read.parent());
    List<Card> glossary = read.glossary().stream().map(view::card).toList();
    List<Card> related = List.of();
    List<Notice> conflicts = null;
    if (subject.state() == State.PAGE) {
      related = related(id, view.pages()).stream()
        .map(view.pages()::get).map(view::card).toList();
      conflicts = read.conflicts();
    } else {
      body = null;
      written = null;
      citations = List.of();
    }
    return new Page(view.card(subject), subject.state().wire(), subject.aliases(), body, written, citations, parent, glossary, related, outsideSources(citations), conflicts);
  }

  /**
   * Subjects whose title or alias starts with every word of {@code q}, fused by reciprocal rank (k = 60) with the
   * subjects of the memories that match it.
   *
   * @throws WikiException 400 {@code invalid_query} or {@code invalid_limit}
   */
  public List<Card> search(String name, String q, int limit) {
    Profile profile = profile(name);
    if (q == null || q.isBlank() || q.length() > MAX_QUERY) throw new WikiException(400, "invalid_query");
    if (limit < 1 || limit > MAX_SEARCH_LIMIT) throw new WikiException(400, "invalid_limit");
    if (!enabled(profile)) return List.of();

    String match = FtsQuery.allPrefixTerms(q);
    List<String> bySubject = match == null ? List.of()
      : store.readWiki(w -> w.searchSubjects(profile.id(), match, POOL));
    List<String> memoryIds = store.searchMemoriesFts(profile.id(), q, POOL).stream().map(Memory::id).toList();
    Map<String, List<String>> owners = store.readWiki(w -> w.subjectsForMemories(profile.id(), memoryIds));
    List<String> byMemory = new ArrayList<>();
    for (String memory : memoryIds) {
      for (String subject : owners.getOrDefault(memory, List.of())) {
        if (!byMemory.contains(subject)) byMemory.add(subject);
      }
    }
    Map<String, Double> scores = new HashMap<>();
    for (List<String> ranking : List.of(bySubject, byMemory)) {
      for (int i = 0; i < ranking.size(); i++) scores.merge(ranking.get(i), 1.0 / (RRF_K + i + 1), Double::sum);
    }
    List<String> ranked = scores.entrySet().stream()
      .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry.comparingByKey()))
      .map(Map.Entry::getKey).toList();
    return store.readWiki(w -> {
      View view = view(w, profile);
      List<Card> cards = new ArrayList<>();
      for (String id : ranked) {
        if (cards.size() == limit) break;
        w.subject(profile.id(), id).map(view::card).ifPresent(cards::add);
      }
      return cards;
    });
  }

  private List<Section> sections(List<WikiData.Section> sections, View view) {
    return sections.stream().map(s -> new Section(s.title(),
      s.subjectIds().stream().map(view.pages()::get).filter(p -> p != null).map(view::card).toList(),
      sections(s.sections(), view))).toList();
  }

  private View view(WikiRepository w, Profile profile) {
    Map<String, Subject> pages = new LinkedHashMap<>();
    w.pages(profile.id()).forEach(s -> pages.put(s.id(), s));
    return new View(profile, pages, w.outline(profile.id()).orElse(null), current(w.articleHeads(profile.id())),
      builds.writing(profile.id()), builds.building(profile.id()));
  }

  /** The {@value #RELATED} other pages sharing the most memories with page {@code id}, then by id. */
  private static List<String> related(String id, Map<String, Subject> pages) {
    Subject page = pages.get(id);
    if (page == null) return List.of();
    Map<String, Long> shared = new HashMap<>();
    for (Subject other : pages.values()) {
      if (other.id().equals(id)) continue;
      long common = other.memoryIds().stream().filter(page.memoryIds()::contains).count();
      if (common > 0) shared.put(other.id(), common);
    }
    return shared.entrySet().stream()
      .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
        .thenComparing(Map.Entry.comparingByKey()))
      .limit(RELATED).map(Map.Entry::getKey).toList();
  }

  /** A suppressed newest article reads as no article, as {@link WikiRepository#currentArticle} does. */
  private static Map<String, ArticleHead> current(Map<String, ArticleHead> heads) {
    Map<String, ArticleHead> out = new HashMap<>();
    heads.forEach((id, head) -> {
      if (!head.suppressed()) out.put(id, head);
    });
    return out;
  }

  /**
   * Each cited memory as it reads now, or, once it is no longer visible (a past value, or a fact superseded since
   * the article was written), as the article's evidence recorded it. Read with the article: an unsuppressed
   * article cites no forgotten memory, because every memory it was written from has a citation row.
   */
  private static List<Citation> citations(WikiRepository w, String profileId, Article article, TemporalSnapshot now) {
    Map<String, VisibleMemory> visible = w.visible(profileId,
        article.evidence().stream().map(EvidenceItem::memoryId).filter(m -> m != null).toList(), now).stream()
      .collect(Collectors.toMap(v -> v.memory().id(), v -> v, (a, b) -> a));
    List<Citation> out = new ArrayList<>();
    for (EvidenceItem item : article.evidence()) {
      VisibleMemory v = visible.get(item.memoryId());
      if (v != null) {
        out.add(new Citation(item.ref(), item.memoryId(), excerpt(v.memory().content()), v.memory().type().wire(),
          item.origin(), v.validity(), item.source()));
      } else if (item.memoryId() != null) {
        List<TemporalValidity> validity = item.validity().stream().map(d -> new TemporalValidity(null, null,
          d.validFrom(), d.validTo(), null, null, null, null, null, null)).toList();
        out.add(new Citation(item.ref(), item.memoryId(), excerpt(item.content()), item.type(), item.origin(), validity, item.source()));
      }
    }
    return out;
  }

  /** The distinct outside sources behind the citations, in citation order; empty when the article is the person's own. */
  private static List<MemoryOrigin> outsideSources(List<Citation> citations) {
    Map<String, MemoryOrigin> bySource = new LinkedHashMap<>();
    citations.stream().map(Citation::source).filter(Objects::nonNull).forEach(s -> bySource.putIfAbsent(s.sourceId(), s));
    return List.copyOf(bySource.values());
  }

  private static String excerpt(String content) {
    String text = content == null ? "" : content.strip();
    return text.length() > EXCERPT ? text.substring(0, EXCERPT) : text;
  }

  /**
   * Which stored subjects became topics and why: every subject with a decision, plus the stored subjects that
   * would be curation candidates now (the stage's own rule, over the stored support, which for a topic that took
   * in merged subjects is the merged support), by prior, each with the state it ended in. A candidate is waiting
   * when it has no decision, or its decision is older than {@code recurateDays}, has no time, or points at a
   * subject that is no longer a candidate. Support growth and name changes cannot be told from the stored, curated
   * subjects, so such a decision is still shown as decided until the next run asks again. No entries while the wiki
   * is off.
   */
  public WikiCurationResponse curation(String name) {
    Profile profile = profile(name);
    var cfg = config.resolve(profile.id()).wiki();
    if (!cfg.enabled()) return new WikiCurationResponse(List.of());
    record Read(List<Subject> subjects, Map<String, Decision> decisions) {}
    Read read = store.readWiki(w -> new Read(w.subjects(profile.id()), w.decisions(profile.id())));
    Map<String, Subject> byId = new HashMap<>();
    read.subjects().forEach(s -> byId.put(s.id(), s));
    Set<String> candidates = WikiStage.candidates(read.subjects(), cfg.minPageSupport(), cfg.curationCandidates())
      .stream().map(Subject::id).collect(Collectors.toSet());
    Instant expired = Instant.now().minus(Duration.ofDays(cfg.recurateDays()));
    List<WikiCurationResponse.Entry> entries = read.subjects().stream()
      .filter(s -> read.decisions().containsKey(s.id()) || candidates.contains(s.id()))
      .sorted(Comparator.comparingDouble(Subject::prior).reversed().thenComparing(Subject::id))
      .map(s -> {
        Decision d = read.decisions().get(s.id());
        Subject into = d == null || d.intoId() == null ? null : byId.get(d.intoId());
        Subject parent = s.parentId() == null ? null : byId.get(s.parentId());
        boolean waiting = d == null || d.decidedAt() == null || d.decidedAt().isBefore(expired)
          || (d.intoId() != null && !candidates.contains(d.intoId()));
        return new WikiCurationResponse.Entry(s.id(), s.title(), s.name(), s.prior(), s.support(), s.places(),
          s.share(), d == null ? null : d.action(), d == null ? null : d.title(), d == null ? null : d.intoId(),
          into == null ? null : into.title(), d == null ? null : d.reason(), d == null ? null : d.decidedAt(),
          waiting, s.state().wire(), s.parentId(), parent == null ? null : parent.title());
      }).toList();
    return new WikiCurationResponse(entries);
  }

  private boolean enabled(Profile profile) {
    return config.resolve(profile.id()).wiki().enabled();
  }

  private Profile profile(String name) {
    return store.findProfile(name).orElseThrow(() -> NotFoundException.profile(name));
  }
}
