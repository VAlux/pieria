package dev.alvo.pieria.documents.read.support;

import javax.xml.stream.XMLStreamReader;

/** Paragraph content in OpenDocument: whitespace collapsing, spaces, tabs and line breaks. */
public final class OdfText {

  /** {@code text:s} is layout padding; a run longer than this adds nothing a reader could use, and a small cap keeps many elements from multiplying the text. */
  private static final int MAX_SPACES = 16;

  private OdfText() {}

  /** Appends character data, collapsing whitespace runs and dropping them at a line start. */
  public static void characters(StringBuilder text, String chars) {
    for (int i = 0; i < chars.length(); i++) {
      char c = chars.charAt(i);
      if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
        int last = text.length() - 1;
        if (last >= 0 && text.charAt(last) != ' ' && text.charAt(last) != '\n') {
          text.append(' ');
        }
      } else {
        text.append(c);
      }
    }
  }

  /**
   * Handles {@code text:s}, {@code text:tab} and {@code text:line-break} when the reader is on their
   * start element; returns whether it did.
   */
  public static boolean inline(StringBuilder text, XMLStreamReader r) {
    if (!OdfPackage.TEXT.equals(r.getNamespaceURI())) {
      return false;
    }
    switch (r.getLocalName()) {
      case "s" -> {
        int count = 1;
        String declared = r.getAttributeValue(OdfPackage.TEXT, "c");
        if (declared != null) {
          try {
            count = Integer.parseInt(declared.strip());
          } catch (NumberFormatException notANumber) {
            count = 1;
          }
        }
        // Consecutive spaces collapse: padding next to whitespace adds nothing, so many elements
        // cannot multiply the text.
        int last = text.length() - 1;
        boolean afterWhitespace = last < 0 || text.charAt(last) == ' ' || text.charAt(last) == '\n';
        if (!afterWhitespace) {
          text.append(" ".repeat(Math.max(0, Math.min(count, MAX_SPACES))));
        }
        return true;
      }
      case "tab" -> {
        text.append(' ');
        return true;
      }
      case "line-break" -> {
        text.append('\n');
        return true;
      }
      default -> {
        return false;
      }
    }
  }
}
