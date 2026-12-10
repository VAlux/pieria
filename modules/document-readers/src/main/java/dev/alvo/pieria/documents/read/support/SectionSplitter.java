package dev.alvo.pieria.documents.read.support;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Splits Markdown by headings and packs long text into size-bounded pieces. */
public final class SectionSplitter {

  private static final int DEFAULT_MAX_LEVEL = 2;

  /** A section; {@code heading} is null for text before the first heading. */
  public record Section(String heading, String text) {}

  private SectionSplitter() {}

  /**
   * Split at {@code #} and {@code ##} lines, keeping each heading with the body that follows. Text
   * with no such headings yields a single section (the whole text, heading null).
   */
  public static List<Section> byHeadings(String markdown) {
    return byHeadings(markdown, DEFAULT_MAX_LEVEL);
  }

  /** As {@link #byHeadings(String)}, but every heading of level 1 to {@code maxLevel} starts a section. */
  public static List<Section> byHeadings(String markdown, int maxLevel) {
    var matcher = Pattern.compile("(?m)^#{1," + maxLevel + "}\\s").matcher(markdown);
    var headingLine = Pattern.compile("^#{1," + maxLevel + "}\\s+(.*?)\\s*$");
    List<Integer> starts = new ArrayList<>();
    while (matcher.find()) {
      starts.add(matcher.start());
    }
    if (starts.isEmpty()) {
      return List.of(new Section(null, markdown));
    }
    List<Section> sections = new ArrayList<>();
    if (starts.getFirst() > 0) {
      sections.add(new Section(null, markdown.substring(0, starts.getFirst())));
    }
    for (int i = 0; i < starts.size(); i++) {
      int from = starts.get(i);
      int to = (i + 1 < starts.size()) ? starts.get(i + 1) : markdown.length();
      String text = markdown.substring(from, to);
      int eol = text.indexOf('\n');
      String firstLine = eol < 0 ? text : text.substring(0, eol);
      var line = headingLine.matcher(firstLine.stripTrailing());
      sections.add(new Section(line.matches() ? line.group(1) : firstLine.strip(), text));
    }
    return sections;
  }

  /**
   * Split into pieces no longer than {@code maxChars}, preferring paragraph ({@code "\n\n"}) then
   * line boundaries, and falling back to a hard character cut. Text already within the limit is
   * returned as-is.
   */
  public static List<String> pack(String text, int maxChars) {
    int limit = Math.max(1, maxChars);
    if (text.length() <= limit) {
      return List.of(text);
    }
    List<String> pieces = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    for (String paragraph : text.split("(?<=\n\n)")) {
      if (paragraph.length() > limit) {
        if (!current.isEmpty()) {
          pieces.add(current.toString());
          current.setLength(0);
        }
        splitLines(paragraph, limit, pieces);
      } else if (current.length() + paragraph.length() > limit) {
        pieces.add(current.toString());
        current.setLength(0);
        current.append(paragraph);
      } else {
        current.append(paragraph);
      }
    }
    if (!current.isEmpty()) {
      pieces.add(current.toString());
    }
    return pieces;
  }

  /** Pack an oversize paragraph by line, hard-cutting any single line longer than the limit. */
  private static void splitLines(String paragraph, int limit, List<String> pieces) {
    StringBuilder current = new StringBuilder();
    for (String line : paragraph.split("(?<=\n)")) {
      if (line.length() > limit) {
        if (!current.isEmpty()) {
          pieces.add(current.toString());
          current.setLength(0);
        }
        for (int i = 0; i < line.length(); i += limit) {
          pieces.add(line.substring(i, Math.min(line.length(), i + limit)));
        }
      } else if (current.length() + line.length() > limit) {
        pieces.add(current.toString());
        current.setLength(0);
        current.append(line);
      } else {
        current.append(line);
      }
    }
    if (!current.isEmpty()) {
      pieces.add(current.toString());
    }
  }
}
