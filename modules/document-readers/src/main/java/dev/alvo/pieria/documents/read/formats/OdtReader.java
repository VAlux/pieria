package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.CellBudget;
import dev.alvo.pieria.documents.read.support.OdfBlocks;
import dev.alvo.pieria.documents.read.support.OdfPackage;
import dev.alvo.pieria.documents.read.support.SafeXml;
import dev.alvo.pieria.documents.read.support.SafeZip;
import dev.alvo.pieria.documents.read.support.SectionParts;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * OpenDocument text ({@code .odt}): {@code content.xml} as Markdown, headings as {@code #}, tables
 * as {@code cell | cell} rows; one part per heading section.
 */
public final class OdtReader implements DocumentReader {

  private static final String MIMETYPE = "application/vnd.oasis.opendocument.text";
  private static final Pattern MARKDOWN_HEADING = Pattern.compile("(?m)^(#{1,6}\\s)");

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "odt",
          "OpenDocument text",
          List.of("odt"),
          List.of(MIMETYPE),
          MIMETYPE,
          false);

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    return OdfPackage.isOdf(probe, MIMETYPE);
  }

  @Override
  public boolean signatureOnly() {
    return true;
  }

  @Override
  public ReadDocument read(ReadInput input) {
    SafeZip zip = SafeZip.open(input.bytes(), input.limits());
    OdfPackage pkg = OdfPackage.open(zip);
    try {
      String markdown = markdown(pkg.content(), new CellBudget(input.limits()));
      return new ReadDocument(
          pkg.title(), pkg.date(), SectionParts.of(markdown, input.limits().maxPartChars()));
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
  }

  private static String markdown(byte[] content, CellBudget budget) throws XMLStreamException {
    XMLStreamReader r = SafeXml.open(content);
    OdfBlocks collector = new OdfBlocks(budget);
    while (r.hasNext()) {
      r.next();
      collector.accept(r);
    }
    List<String> blocks = new ArrayList<>();
    for (OdfBlocks.Block block : collector.drain(0)) {
      blocks.add(
          block.level() > 0
              ? "#".repeat(block.level()) + " " + block.text()
              : escapeHeadings(block.text()));
    }
    return String.join("\n\n", blocks);
  }

  /** Backslash-escape any line that would read as a Markdown heading, so only real headings split. */
  private static String escapeHeadings(String text) {
    return MARKDOWN_HEADING.matcher(text).replaceAll("\\\\$1");
  }
}
