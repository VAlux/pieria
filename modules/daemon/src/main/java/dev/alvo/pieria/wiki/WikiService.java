package dev.alvo.pieria.wiki;

import dev.alvo.pieria.api.response.GeneratedBy;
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
import dev.alvo.pieria.wiki.WikiData.EvidenceItem;
import dev.alvo.pieria.wiki.WikiData.Outline;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import dev.alvo.pieria.wiki.WikiData.VisibleMemory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

  /** What one read sees: the subjects, the outline and the profile's current articles by subject id. */
  private record View(Profile profile, List<Subject> subjects, Map<String, Subject> byId, Outline outline,
                      Map<String, Article> articles, Set<String> writing, boolean building) {

    Card card(Subject s) {
      return card(s.id(), s.title(), s.kind().wire(), s.support(), s.signature());
    }

    Card home() {
      List<Subject> pages = outline == null ? List.of()
        : WikiArticleWriter.homePages(outline.sections(), byId).values().stream().toList();
      String signature = outline == null ? null : WikiArticleWriter.homeSignature(pages);
      return card(WikiArticleWriter.HOME, "Home", "home", pages.size(), signature);
    }

    private Card card(String id, String title, String kind, int support, String signature) {
      Article article = articles.get(id);
      String state = article == null ? ABSENT : article.subjectSignature().equals(signature) ? CURRENT : STALE;
      if (writing.contains(id) || building && !CURRENT.equals(state)) state = WRITING;
      GeneratedBy by = article == null || article.generatedBy() == null ? null : article.generatedBy().toGeneratedBy();
      return new Card(id, title, kind, support, state, by);
    }
  }

  public Overview overview(String name) {
    Profile profile = profile(name);
    if (!enabled(profile)) return new Overview(false, null, List.of(), null);
    View view = view(profile);
    List<Section> sections = view.outline() == null ? List.of() : sections(view.outline().sections(), view);
    return new Overview(true, view.home(), sections, view.outline() == null ? null : view.outline().source());
  }

  public Status status(String name) {
    Profile profile = profile(name);
    if (!enabled(profile)) return new Status(false, null, 0, 0, 0, 0, 0, 0, null, List.of());
    View plain = view(profile);
    // Counts follow what each article is, not whether a task is running for it.
    View view = new View(plain.profile(), plain.subjects(), plain.byId(), plain.outline(), plain.articles(), Set.of(),
      false);
    List<Subject> pages = plain.subjects().stream().filter(s -> s.state() == State.PAGE).toList();
    Map<String, Long> states = pages.stream().collect(Collectors.groupingBy(s -> view.card(s).article(),
      Collectors.counting()));
    return new Status(true, store.readWiki(w -> w.resolvedAt(profile.id())), plain.subjects().size(), pages.size(),
      (int) plain.subjects().stream().filter(s -> s.state() == State.GLOSSARY).count(),
      states.getOrDefault(CURRENT, 0L).intValue(), states.getOrDefault(STALE, 0L).intValue(),
      states.getOrDefault(ABSENT, 0L).intValue(), plain.outline() == null ? null : plain.outline().source(),
      List.copyOf(plain.writing()));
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
    View view = view(profile);
    boolean home = WikiArticleWriter.HOME.equals(id);
    Subject subject = view.byId().get(id);
    if (subject == null && !home) throw new WikiException(404, "subject_not_found");
    Article article = view.articles().get(id);
    List<Citation> citations = article == null ? List.of() : citations(profile.id(), article);
    String body = article == null ? null : article.body();
    var written = article == null ? null : article.createdAt();
    if (home) {
      return new Page(view.home(), List.of(), body, written, citations, null, List.of(), List.of());
    }
    Card parent = subject.parentId() == null || !view.byId().containsKey(subject.parentId()) ? null
      : view.card(view.byId().get(subject.parentId()));
    List<Card> glossary = view.subjects().stream()
      .filter(s -> s.state() == State.GLOSSARY && id.equals(s.parentId())).map(view::card).toList();
    List<Card> related = List.of();
    if (subject.state() == State.PAGE) {
      List<Subject> pages = view.subjects().stream().filter(s -> s.state() == State.PAGE).toList();
      related = WikiStage.related(pages).getOrDefault(id, List.of()).stream().map(view.byId()::get)
        .map(view::card).toList();
    } else {
      body = null;
      written = null;
      citations = List.of();
    }
    return new Page(view.card(subject), subject.aliases(), body, written, citations, parent, glossary, related);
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
    View view = view(profile);
    return scores.entrySet().stream()
      .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()).thenComparing(Map.Entry.comparingByKey()))
      .map(e -> view.byId().get(e.getKey())).filter(s -> s != null).limit(limit).map(view::card).toList();
  }

  private List<Section> sections(List<WikiData.Section> sections, View view) {
    return sections.stream().map(s -> new Section(s.title(),
      s.subjectIds().stream().map(view.byId()::get).filter(p -> p != null).map(view::card).toList(),
      sections(s.sections(), view))).toList();
  }

  private View view(Profile profile) {
    record Read(List<Subject> subjects, Outline outline, Map<String, Article> articles) {}
    Read read = store.readWiki(w -> {
      List<Subject> subjects = w.subjects(profile.id());
      Map<String, Article> articles = new HashMap<>();
      for (String id : subjects.stream().filter(s -> s.state() == State.PAGE).map(Subject::id).toList()) {
        w.currentArticle(profile.id(), id).ifPresent(a -> articles.put(id, a));
      }
      w.currentArticle(profile.id(), WikiArticleWriter.HOME).ifPresent(a -> articles.put(WikiArticleWriter.HOME, a));
      return new Read(subjects, w.outline(profile.id()).orElse(null), articles);
    });
    Map<String, Subject> byId = new LinkedHashMap<>();
    read.subjects().forEach(s -> byId.put(s.id(), s));
    return new View(profile, read.subjects(), byId, read.outline(), read.articles(), builds.writing(profile.id()),
      builds.building(profile.id()));
  }

  /** Each cited memory as it reads now; those no longer visible are left out. */
  private List<Citation> citations(String profileId, Article article) {
    TemporalSnapshot now = store.temporalSnapshot(null, null);
    Map<String, VisibleMemory> visible = store.readWiki(w -> w.visible(profileId,
      article.evidence().stream().map(EvidenceItem::memoryId).filter(m -> m != null).toList(), now)).stream()
      .collect(Collectors.toMap(v -> v.memory().id(), v -> v, (a, b) -> a));
    List<Citation> out = new ArrayList<>();
    for (EvidenceItem item : article.evidence()) {
      VisibleMemory v = visible.get(item.memoryId());
      if (v == null) continue;
      String content = v.memory().content() == null ? "" : v.memory().content().strip();
      out.add(new Citation(item.ref(), item.memoryId(),
        content.length() > EXCERPT ? content.substring(0, EXCERPT) : content, v.memory().type().wire(),
        item.origin(), v.validity()));
    }
    return out;
  }

  private boolean enabled(Profile profile) {
    return config.resolve(profile.id()).wiki().enabled();
  }

  private Profile profile(String name) {
    return store.findProfile(name).orElseThrow(() -> NotFoundException.profile(name));
  }
}
