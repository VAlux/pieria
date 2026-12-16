package dev.alvo.pieria.wiki;

import dev.alvo.pieria.tools.PromptTemplateLoader;
import dev.alvo.pieria.wiki.WikiData.ArticleInput;
import dev.alvo.pieria.wiki.WikiData.OutlineEntry;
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
   * The article prompt for {@code input}. A placeholder that renders the input as JSON so evidence
   * gathering can measure its budget; the article prompt text replaces it.
   */
  public static String article(ArticleInput input) {
    Map<String, Object> data = new LinkedHashMap<>();
    var subject = input.subject();
    data.put("subject", Map.of("id", subject.id(), "title", subject.title(), "kind", subject.kind().wire(),
      "aliases", subject.aliases()));
    data.put("evidence", input.evidence());
    data.put("temporalFacts", input.temporalFacts());
    data.put("claims", input.claims());
    data.put("links", input.links());
    data.put("glossary", input.glossary());
    data.put("outputTokens", input.outputTokens());
    return JSON.writeValueAsString(data);
  }
}
