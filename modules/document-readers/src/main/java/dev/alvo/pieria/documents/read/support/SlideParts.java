package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.ReadPart;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns one slide into labelled parts: {@code slide N — Title}, speaker notes appended under
 * "Notes:", a slide longer than the part size split into parts sharing its locator and label.
 */
public final class SlideParts {

  private SlideParts() {}

  /** Appends the parts of a slide; nothing when it has neither text nor notes. */
  public static void add(
      List<ReadPart> parts, int number, String title, String text, String notes, int maxPartChars) {
    String all = text;
    if (!notes.isEmpty()) {
      all = all.isEmpty() ? "Notes:\n" + notes : all + "\n\nNotes:\n" + notes;
    }
    if (all.isEmpty()) {
      return;
    }
    Map<String, Object> locator = new LinkedHashMap<>();
    locator.put("slide", number);
    String label = "slide " + number;
    if (title != null) {
      locator.put("title", title);
      label += " — " + title;
    }
    for (String piece : SectionSplitter.pack(all, maxPartChars)) {
      if (!piece.isBlank()) {
        parts.add(new ReadPart(new LinkedHashMap<>(locator), label, piece));
      }
    }
  }
}
