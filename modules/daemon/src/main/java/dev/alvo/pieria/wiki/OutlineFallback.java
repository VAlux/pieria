package dev.alvo.pieria.wiki;

import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.Section;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The outline used when the model has none to give: pages grouped by what they are. */
public final class OutlineFallback {
  private static final List<String> ORDER =
    List.of("Projects", "Concepts", "Tools", "People", "Topics", "Code", "Other");

  private OutlineFallback() {}

  /** Sections in the fixed order Projects, Concepts, Tools, People, Topics, Code, Other; empty ones omitted. */
  public static List<Section> byKind(List<Subject> pages) {
    Map<String, List<String>> groups = new LinkedHashMap<>();
    ORDER.forEach(title -> groups.put(title, new ArrayList<>()));
    for (Subject page : pages) {
      groups.get(title(page)).add(page.id());
    }
    List<Section> sections = new ArrayList<>();
    groups.forEach((title, ids) -> {
      if (!ids.isEmpty()) {
        sections.add(new Section(title, List.copyOf(ids), List.of()));
      }
    });
    return List.copyOf(sections);
  }

  private static String title(Subject page) {
    if (page.kind() == Kind.CLUSTER) {
      return "Topics";
    }
    if (page.kind() == Kind.CODE) {
      return "Code";
    }
    String type = page.entityType() == null ? "" : page.entityType().toLowerCase(Locale.ROOT);
    return switch (type) {
      case "project" -> "Projects";
      case "concept" -> "Concepts";
      case "tool" -> "Tools";
      case "person" -> "People";
      default -> "Other";
    };
  }
}
