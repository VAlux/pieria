package dev.alvo.pieria.documents;

/**
 * The title pasted text gets when the person gives none. The ingestor recognizes it by the same rule,
 * so a title the person typed is kept and one made here gives way to the title the reader finds.
 */
final class PastedText {

  static final int TITLE_CHARS = 80;

  private PastedText() {
  }

  /** The first non-blank line, stripped and cut to {@value #TITLE_CHARS} characters. */
  static String defaultTitle(String text) {
    String line = text.lines().map(String::strip).filter(candidate -> !candidate.isEmpty()).findFirst().orElse("");
    return line.codePointCount(0, line.length()) <= TITLE_CHARS
      ? line
      : line.substring(0, line.offsetByCodePoints(0, TITLE_CHARS));
  }
}
