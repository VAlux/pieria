package dev.alvo.pieria.wiki;

import dev.alvo.pieria.tools.PromptTemplateLoader;
import dev.alvo.pieria.wiki.WikiData.ArticleInput;
import dev.alvo.pieria.wiki.WikiData.EvidenceItem;
import dev.alvo.pieria.wiki.WikiData.OutlineEntry;
import dev.alvo.pieria.wiki.WikiData.Section;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.ObjectMapper;

/** Renders the wiki's model prompts. */
public final class WikiPrompts {
  private static final ObjectMapper JSON = new ObjectMapper();

  private WikiPrompts() {}

  /** The outline prompt for {@code entries}, which reach the model as JSON data. */
  public static String outline(String profileName, List<OutlineEntry> entries) {
    return PromptTemplateLoader.render("wiki-outline",
      Map.of("profile", profileName, "entries", JSON.writeValueAsString(entries)));
  }

  /**
   * The curation prompt: the topics kept so far as {id, title}, and each candidate of {@code batch} with its
   * measures, neighbours and samples. Field order is fixed so the prompt is deterministic; the extractor's entity
   * type never reaches it.
   */
  public static String curation(String profileName, List<Subject> kept, List<Subject> batch,
                                Map<String, WikiData.Hint> hints) {
    List<Map<String, Object>> keptData = kept.stream().map(s -> {
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("id", s.id());
      out.put("title", s.title());
      return out;
    }).toList();
    List<Map<String, Object>> candidates = batch.stream().map(s -> {
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("id", s.id());
      out.put("title", s.title());
      out.put("kind", s.kind().wire());
      out.put("aliases", s.aliases().stream().limit(5).toList());
      out.put("support", s.support());
      out.put("places", s.places());
      out.put("share", s.share());
      WikiData.Hint hint = hints.get(s.id());
      out.put("neighbours", hint == null ? List.of() : hint.neighbours().stream().map(n -> {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", n.id());
        m.put("title", n.title());
        m.put("similarity", n.similarity());
        return m;
      }).toList());
      out.put("samples", hint == null ? List.of() : hint.samples().stream().map(x -> {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("content", x.content());
        if (x.source() != null) m.put("source", x.source());
        return m;
      }).toList());
      return out;
    }).toList();
    return PromptTemplateLoader.render("wiki-curate", Map.of("profile", profileName,
      "kept", JSON.writeValueAsString(keptData), "candidates", JSON.writeValueAsString(candidates)));
  }

  /**
   * The article prompt for {@code input}; every evidence item's content reaches it verbatim, JSON-escaped, with
   * only its ref, type, origin and validity dates beside it.
   */
  public static String article(ArticleInput input) {
    Map<String, Object> data = new LinkedHashMap<>();
    var subject = input.subject();
    data.put("subject", Map.of("id", subject.id(), "title", subject.title(), "kind", subject.kind().wire(),
      "aliases", subject.aliases()));
    data.put("evidence", evidence(input.evidence()));
    if (!input.conflicts().isEmpty()) {
      data.put("conflicts", input.conflicts().stream().map(c -> {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("refs", c.refs());
        out.put("reason", c.reason());
        return out;
      }).toList());
    }
    data.put("temporalFacts", input.temporalFacts());
    data.put("claims", input.claims());
    data.put("links", input.links());
    data.put("glossary", input.glossary());
    return PromptTemplateLoader.render("wiki-article",
      Map.of("outputTokens", String.valueOf(input.outputTokens()), "data", JSON.writeValueAsString(data),
        "outsideRules", outsideRules(input.evidence())
          + (input.conflicts().isEmpty() ? "" : PromptTemplateLoader.load("wiki-conflict-rules"))));
  }

  /**
   * The home page prompt: the outline's sections, the pages they place and one evidence item per page. Each page
   * reaches the model as its title and, when its item made the cut, the ref of that item, so the model can say
   * what the page is about and cite it.
   *
   * @param pageRefs each page's evidence ref; refs not among {@code evidence} are left out
   */
  public static String home(String profileName, List<Section> sections, Map<String, Subject> pages,
                            List<EvidenceItem> evidence, Map<String, String> pageRefs) {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("sections", sections.stream().map(s -> sectionData(s, pages)).toList());
    Set<String> kept = new HashSet<>();
    evidence.forEach(e -> kept.add(e.ref()));
    Map<String, Map<String, String>> cards = new LinkedHashMap<>();
    pages.forEach((id, page) -> {
      Map<String, String> card = new LinkedHashMap<>();
      card.put("title", page.title());
      String ref = pageRefs.get(id);
      if (ref != null && kept.contains(ref)) card.put("evidence", ref);
      cards.put(id, card);
    });
    data.put("pages", cards);
    data.put("evidence", evidence(evidence));
    return PromptTemplateLoader.render("wiki-home",
      Map.of("profile", profileName, "data", JSON.writeValueAsString(data), "outsideRules", outsideRules(evidence)));
  }

  /** The rules for outside evidence, or nothing when every item is the person's own, so own-only prompts are unchanged. */
  private static String outsideRules(List<EvidenceItem> items) {
    return items.stream().anyMatch(i -> i.source() != null) ? PromptTemplateLoader.load("wiki-outside-rules") : "";
  }

  /** What the model reads of each item: no memory id, assertion ids, fact group or payload. */
  private static List<Map<String, Object>> evidence(List<EvidenceItem> items) {
    return items.stream().map(item -> {
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ref", item.ref());
      out.put("type", item.type());
      out.put("origin", item.origin());
      if (item.source() != null) out.put("source", item.source().renderLabel());
      out.put("content", item.content());
      out.put("validity", item.validity().stream().map(v -> {
        Map<String, String> dates = new LinkedHashMap<>();
        dates.put("validFrom", v.validFrom() == null ? null : v.validFrom().toString());
        dates.put("validTo", v.validTo() == null ? null : v.validTo().toString());
        return dates;
      }).toList());
      return out;
    }).toList();
  }

  private static Map<String, Object> sectionData(Section section, Map<String, Subject> pages) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("title", section.title());
    out.put("pages", section.subjectIds());
    out.put("sections", section.sections().stream().map(s -> sectionData(s, pages)).toList());
    return out;
  }
}
