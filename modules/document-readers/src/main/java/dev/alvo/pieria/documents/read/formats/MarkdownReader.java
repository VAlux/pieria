package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.support.CellBudget;
import dev.alvo.pieria.documents.read.support.SectionParts;
import dev.alvo.pieria.documents.read.support.TextDecoding;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Markdown: one part per {@code #}/{@code ##} section; the title is the first {@code #} heading. */
public final class MarkdownReader implements DocumentReader {

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "md",
          "Markdown",
          List.of("md", "markdown"),
          List.of("text/markdown"),
          "text/markdown",
          false);
  private static final Pattern TITLE = Pattern.compile("(?m)^#[ \\t]+(.+?)[ \\t]*$");

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    return TextDecoding.looksLikeText(probe);
  }

  @Override
  public ReadDocument read(ReadInput input) {
    String text = TextDecoding.decode(input.bytes()).replace("\r\n", "\n").replace('\r', '\n');
    Matcher title = TITLE.matcher(text);
    String titleText = title.find() ? title.group(1) : null;
    List<ReadPart> parts = SectionParts.of(text, input.limits().maxPartChars());
    return new ReadDocument(titleText, null, new CellBudget(input).parts(parts));
  }
}
