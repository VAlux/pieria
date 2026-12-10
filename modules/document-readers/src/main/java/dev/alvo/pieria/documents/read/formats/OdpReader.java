package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.CellBudget;
import dev.alvo.pieria.documents.read.support.OdfBlocks;
import dev.alvo.pieria.documents.read.support.OdfPackage;
import dev.alvo.pieria.documents.read.support.SafeXml;
import dev.alvo.pieria.documents.read.support.SafeZip;
import dev.alvo.pieria.documents.read.support.SlideParts;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * OpenDocument presentations ({@code .odp}): one part per visible slide, with the title frame's
 * text (else a deliberate {@code draw:name}) as its title, tables as {@code cell | cell} rows and
 * speaker notes under "Notes:". A slide too long for one part is split into parts sharing its
 * locator.
 */
public final class OdpReader implements DocumentReader {

  private static final String MIMETYPE = "application/vnd.oasis.opendocument.presentation";
  private static final Set<String> CHROME = Set.of("page-number", "date-time", "footer", "header");
  /** The names an editor gives a slide nobody named: "page1", "Slide 2". */
  private static final Pattern DEFAULT_NAME = Pattern.compile("(?i)(page|slide)\\s*\\d+");

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "odp",
          "OpenDocument presentation",
          List.of("odp"),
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
      return new ReadDocument(
          pkg.title(), pkg.date(), slides(pkg.content(), input.limits(), new CellBudget(input)));
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
  }

  private static List<ReadPart> slides(byte[] content, ReadLimits limits, CellBudget budget)
      throws XMLStreamException {
    XMLStreamReader r = SafeXml.open(content);
    OdfBlocks collector = new OdfBlocks(budget);
    Set<String> hiddenStyles = new HashSet<>();
    List<ReadPart> parts = new ArrayList<>();
    String styleName = null;
    int number = 0;
    boolean inPage = false;
    boolean hidden = false;
    boolean inNotes = false;
    String name = null;
    String title = null;
    List<String> slide = null;
    List<String> notes = null;
    int frameDepth = 0;
    int frameStart = 0;
    String frameClass = null;

    while (r.hasNext()) {
      int event = r.next();
      boolean start = event == XMLStreamConstants.START_ELEMENT;
      boolean end = event == XMLStreamConstants.END_ELEMENT;
      String ns = start || end ? r.getNamespaceURI() : null;
      String local = start || end ? r.getLocalName() : null;
      if (start && OdfPackage.STYLE.equals(ns) && local.equals("style")) {
        styleName = r.getAttributeValue(OdfPackage.STYLE, "name");
      } else if (start
          && OdfPackage.STYLE.equals(ns)
          && local.equals("drawing-page-properties")) {
        if (styleName != null
            && "hidden".equals(r.getAttributeValue(OdfPackage.PRESENTATION, "visibility"))) {
          hiddenStyles.add(styleName);
        }
      } else if (end && OdfPackage.STYLE.equals(ns) && local.equals("style")) {
        styleName = null;
      } else if (start && !inPage && OdfPackage.DRAW.equals(ns) && local.equals("page")) {
        inPage = true;
        number++;
        name = r.getAttributeValue(OdfPackage.DRAW, "name");
        hidden = hiddenStyles.contains(r.getAttributeValue(OdfPackage.DRAW, "style-name"));
        title = null;
        slide = new ArrayList<>();
        notes = new ArrayList<>();
        collector.drain(0);
      } else if (inPage) {
        if (start && OdfPackage.PRESENTATION.equals(ns) && local.equals("notes")) {
          inNotes = true;
        } else if (end && OdfPackage.PRESENTATION.equals(ns) && local.equals("notes")) {
          inNotes = false;
        } else if (start && OdfPackage.DRAW.equals(ns) && local.equals("frame")) {
          if (frameDepth++ == 0) {
            frameStart = collector.size();
            frameClass = r.getAttributeValue(OdfPackage.PRESENTATION, "class");
          }
        } else if (end && OdfPackage.DRAW.equals(ns) && local.equals("frame")) {
          if (--frameDepth == 0) {
            String text = join(collector.drain(frameStart));
            if (!text.isEmpty() && (frameClass == null || !CHROME.contains(frameClass))) {
              (inNotes ? notes : slide).add(text);
              if (!inNotes && "title".equals(frameClass) && title == null) {
                title = text.replaceAll("\\s+", " ").strip();
              }
            }
          }
        } else if (end && OdfPackage.DRAW.equals(ns) && local.equals("page")) {
          inPage = false;
          String leftover = join(collector.drain(0));
          if (!leftover.isEmpty()) {
            slide.add(leftover);
          }
          if (!hidden) {
            String shownTitle = title;
            if (shownTitle == null && name != null && !name.isBlank()
                && !DEFAULT_NAME.matcher(name.strip()).matches()) {
              shownTitle = name.strip();
            }
            SlideParts.add(
                parts,
                number,
                shownTitle,
                String.join("\n\n", slide),
                String.join("\n\n", notes),
                limits.maxPartChars());
          }
        }
        collector.accept(r);
      }
    }
    return parts;
  }

  private static String join(List<OdfBlocks.Block> blocks) {
    return String.join("\n", blocks.stream().map(OdfBlocks.Block::text).toList());
  }
}
