package dev.alvo.pieria.documents.read;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One citable part of a document. Locator keys come from {@code page, slide, title, sheet,
 * firstRow, lastRow, overview, chapter, section}; the map is insertion-ordered. Labels and string
 * locator values are names, not content: longer than {@value #MAX_NAME_CHARS} characters they are
 * cut to one short of that and an ellipsis, so a hostile name repeated over many parts stays small.
 */
public record ReadPart(Map<String, Object> locator, String label, String text) {

  public static final int MAX_NAME_CHARS = 200;

  public ReadPart {
    label = capName(label);
    if (locator != null) {
      Map<String, Object> copy = new LinkedHashMap<>();
      locator.forEach((key, value) -> copy.put(key, value instanceof String s ? capName(s) : value));
      locator = Collections.unmodifiableMap(copy);
    }
  }

  /** The name cut to {@value #MAX_NAME_CHARS} characters at most; shorter names are unchanged. */
  public static String capName(String name) {
    return name == null || name.length() <= MAX_NAME_CHARS
        ? name
        : name.substring(0, MAX_NAME_CHARS - 1) + "…";
  }
}
