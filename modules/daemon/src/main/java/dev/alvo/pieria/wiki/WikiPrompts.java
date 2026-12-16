package dev.alvo.pieria.wiki;

import dev.alvo.pieria.tools.PromptTemplateLoader;
import dev.alvo.pieria.wiki.WikiData.OutlineEntry;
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
}
