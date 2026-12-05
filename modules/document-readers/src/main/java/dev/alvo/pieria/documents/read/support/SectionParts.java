package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.ReadPart;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns Markdown into labelled parts: one per heading section ({@code #} to {@code ######}) ({@code beginning}
 * before the first heading), a section longer than the part size split into
 * {@code section X, part N}. Shared by every reader that produces Markdown.
 */
public final class SectionParts {

  private static final int MAX_HEADING_LEVEL = 6;

  private SectionParts() {}

  public static List<ReadPart> of(String markdown, int maxPartChars) {
    return of(markdown, Map.of(), null, maxPartChars);
  }

  /**
   * As {@link #of(String, int)}, for a section inside a larger unit (an EPUB chapter): every locator
   * starts with {@code baseLocator}, and every label starts with {@code labelPrefix} (when not null)
   * in place of {@code beginning}, then {@code " · section X"} for a heading section.
   */
  public static List<ReadPart> of(
      String markdown, Map<String, Object> baseLocator, String labelPrefix, int maxPartChars) {
    List<ReadPart> parts = new ArrayList<>();
    for (SectionSplitter.Section section : SectionSplitter.byHeadings(markdown, MAX_HEADING_LEVEL)) {
      String body = section.text().strip();
      if (body.isEmpty()) {
        continue;
      }
      String label = label(labelPrefix, section.heading());
      List<String> pieces = SectionSplitter.pack(body, maxPartChars);
      for (int i = 0; i < pieces.size(); i++) {
        String piece = pieces.get(i).strip();
        if (piece.isEmpty()) {
          continue;
        }
        Map<String, Object> locator = new LinkedHashMap<>(baseLocator);
        if (section.heading() != null) {
          locator.put("section", section.heading());
        }
        parts.add(new ReadPart(locator, i == 0 ? label : label + ", part " + (i + 1), piece));
      }
    }
    return parts;
  }

  private static String label(String prefix, String heading) {
    if (prefix == null) {
      return heading == null ? "beginning" : "section " + heading;
    }
    return heading == null ? prefix : prefix + " · section " + heading;
  }
}
