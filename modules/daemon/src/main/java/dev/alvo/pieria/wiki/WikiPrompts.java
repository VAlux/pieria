package dev.alvo.pieria.wiki;

import dev.alvo.pieria.tools.PromptTemplateLoader;
import dev.alvo.pieria.wiki.WikiData.ArticleInput;
import dev.alvo.pieria.wiki.WikiData.EvidenceItem;
import dev.alvo.pieria.wiki.WikiData.OutlineEntry;
import dev.alvo.pieria.wiki.WikiData.Section;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
   * The article prompt for {@code input}; every evidence item's content reaches it verbatim, JSON-escaped, with
   * only its ref, type, origin and validity dates beside it.
   */
  public static String article(ArticleInput input) {
    Map<String, Object> data = new LinkedHashMap<>();
    var subject = input.subject();
    data.put("subject", Map.of("id", subject.id(), "title", subject.title(), "kind", subject.kind().wire(),
      "aliases", subject.aliases()));
    data.put("evidence", evidence(input.evidence()));
    data.put("temporalFacts", input.temporalFacts());
    data.put("claims", input.claims());
    data.put("links", input.links());
    data.put("glossary", input.glossary());
    return PromptTemplateLoader.render("wiki-article",
      Map.of("outputTokens", String.valueOf(input.outputTokens()), "data", JSON.writeValueAsString(data)));
  }

  /**
   * The home page prompt: the outline's sections, the pages they place (id to title) and one evidence item
   * per page.
   */
  public static String home(String profileName, List<Section> sections, Map<String, Subject> pages,
                            List<EvidenceItem> evidence) {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("sections", sections.stream().map(s -> sectionData(s, pages)).toList());
    Map<String, String> titles = new LinkedHashMap<>();
    pages.forEach((id, page) -> titles.put(id, page.title()));
    data.put("pages", titles);
    data.put("evidence", evidence(evidence));
    return PromptTemplateLoader.render("wiki-home",
      Map.of("profile", profileName, "data", JSON.writeValueAsString(data)));
  }

  /** What the model reads of each item: no memory id, assertion ids, fact group or payload. */
  private static List<Map<String, Object>> evidence(List<EvidenceItem> items) {
    return items.stream().map(item -> {
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ref", item.ref());
      out.put("type", item.type());
      out.put("origin", item.origin());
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
