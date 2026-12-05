package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.OoxmlPackage;
import dev.alvo.pieria.documents.read.support.SafeXml;
import dev.alvo.pieria.documents.read.support.SafeZip;
import dev.alvo.pieria.documents.read.support.SectionSplitter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * PowerPoint ({@code .pptx}, {@code .pptm}): one part per visible slide in {@code sldIdLst} order,
 * with the title placeholder as its title, tables as {@code cell | cell} rows and speaker notes
 * under "Notes:". A slide too long for one part is split into parts sharing its locator. Macros are
 * never read.
 */
public final class PptxReader implements DocumentReader {

  private static final String MAIN_PART = "ppt/presentation.xml";
  private static final String NOTES_FOLDER = "ppt/notesSlides/";
  private static final String P = "http://schemas.openxmlformats.org/presentationml/2006/main";
  private static final String A = "http://schemas.openxmlformats.org/drawingml/2006/main";
  private static final String R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
  private static final String MC = "http://schemas.openxmlformats.org/markup-compatibility/2006";
  private static final Set<String> TITLES = Set.of("title", "ctrTitle");
  private static final Set<String> NOTES_CHROME = Set.of("sldNum", "dt", "ftr", "hdr");

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "pptx",
          "Presentation",
          List.of("pptx", "pptm"),
          List.of(
              "application/vnd.openxmlformats-officedocument.presentationml.presentation",
              "application/vnd.ms-powerpoint.presentation.macroEnabled.12"),
          "application/vnd.openxmlformats-officedocument.presentationml.presentation",
          false);

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    return OoxmlPackage.isOoxml(probe, "/" + MAIN_PART);
  }

  @Override
  public boolean signatureOnly() {
    return true;
  }

  @Override
  public ReadDocument read(ReadInput input) {
    SafeZip zip = SafeZip.open(input.bytes(), input.limits());
    byte[] presentation = zip.bytes(MAIN_PART);
    if (presentation == null) {
      throw new UnreadableDocumentException("the file could not be read");
    }
    OoxmlPackage pkg = OoxmlPackage.open(zip);
    try {
      Map<String, String> rels = pkg.relationships(MAIN_PART);
      List<ReadPart> parts = new ArrayList<>();
      int number = 0;
      for (String relId : slideRelationshipIds(presentation)) {
        number++;
        String path = rels.get(relId);
        byte[] slideXml = path == null ? null : zip.bytes(path);
        if (slideXml == null) {
          continue;
        }
        Content slide = parse(slideXml, false);
        if (slide.hidden) {
          continue;
        }
        String notes = notesText(pkg, zip, path);
        addParts(parts, number, slide, notes, input.limits().maxPartChars());
      }
      return new ReadDocument(pkg.title(), pkg.modified(), parts);
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
  }

  private static void addParts(List<ReadPart> parts, int number, Content slide, String notes, int max) {
    String text = slide.text;
    if (!notes.isEmpty()) {
      text = text.isEmpty() ? "Notes:\n" + notes : text + "\n\nNotes:\n" + notes;
    }
    if (text.isEmpty()) {
      return;
    }
    Map<String, Object> locator = new LinkedHashMap<>();
    locator.put("slide", number);
    String label = "slide " + number;
    if (slide.title != null) {
      locator.put("title", slide.title);
      label += " — " + slide.title;
    }
    for (String piece : SectionSplitter.pack(text, max)) {
      if (!piece.isBlank()) {
        parts.add(new ReadPart(new LinkedHashMap<>(locator), label, piece));
      }
    }
  }

  private static String notesText(OoxmlPackage pkg, SafeZip zip, String slidePath)
      throws XMLStreamException {
    for (String target : pkg.relationships(slidePath).values()) {
      if (target.startsWith(NOTES_FOLDER)) {
        byte[] xml = zip.bytes(target);
        return xml == null ? "" : parse(xml, true).text;
      }
    }
    return "";
  }

  private static List<String> slideRelationshipIds(byte[] presentation) throws XMLStreamException {
    List<String> ids = new ArrayList<>();
    XMLStreamReader r = SafeXml.open(presentation);
    while (r.hasNext()) {
      if (r.next() == XMLStreamConstants.START_ELEMENT
          && "sldId".equals(r.getLocalName())
          && P.equals(r.getNamespaceURI())) {
        String id = r.getAttributeValue(R, "id");
        ids.add(id == null ? "" : id);
      }
    }
    return ids;
  }

  private static final class Content {
    String title;
    boolean hidden;
    String text = "";
  }

  private static final class Shape {
    boolean title;
    boolean chrome;
    final List<String> paragraphs = new ArrayList<>();
  }

  private static final class Table {
    final List<String> rows = new ArrayList<>();
    List<String> cells;
    StringBuilder cell;
  }

  /** Text of a slide or notes slide in document order; notes drop the number, date and footers. */
  private static Content parse(byte[] xml, boolean notes) throws XMLStreamException {
    XMLStreamReader r = SafeXml.open(xml);
    Content content = new Content();
    List<String> blocks = new ArrayList<>();
    Deque<Shape> shapes = new ArrayDeque<>();
    Deque<Table> tables = new ArrayDeque<>();
    StringBuilder paragraph = null;
    int fallback = 0;
    while (r.hasNext()) {
      int event = r.next();
      String ns = r.getNamespaceURI();
      if (event == XMLStreamConstants.START_ELEMENT) {
        String name = r.getLocalName();
        if (MC.equals(ns) && name.equals("Fallback")) {
          fallback++;
          continue;
        }
        if (fallback > 0) {
          continue;
        }
        if (P.equals(ns)) {
          switch (name) {
            case "sld" -> content.hidden = "0".equals(r.getAttributeValue(null, "show"));
            case "sp" -> shapes.push(new Shape());
            case "ph" -> {
              String type = r.getAttributeValue(null, "type");
              if (!shapes.isEmpty() && type != null) {
                shapes.peek().title = TITLES.contains(type);
                shapes.peek().chrome = NOTES_CHROME.contains(type);
              }
            }
            default -> {}
          }
        } else if (A.equals(ns)) {
          switch (name) {
            case "p" -> paragraph = new StringBuilder();
            case "t" -> {
              String text = r.getElementText();
              if (paragraph != null) {
                paragraph.append(text);
              }
            }
            case "br" -> {
              if (paragraph != null) {
                paragraph.append('\n');
              }
            }
            case "tbl" -> tables.push(new Table());
            case "tr" -> {
              if (!tables.isEmpty()) {
                tables.peek().cells = new ArrayList<>();
              }
            }
            case "tc" -> {
              if (!tables.isEmpty()) {
                tables.peek().cell = new StringBuilder();
              }
            }
            default -> {}
          }
        }
      } else if (event == XMLStreamConstants.END_ELEMENT) {
        String name = r.getLocalName();
        if (MC.equals(ns) && name.equals("Fallback")) {
          fallback--;
          continue;
        }
        if (fallback > 0) {
          continue;
        }
        if (P.equals(ns) && name.equals("sp") && !shapes.isEmpty()) {
          Shape shape = shapes.pop();
          boolean skip = notes && shape.chrome;
          if (!skip && !shape.paragraphs.isEmpty()) {
            blocks.add(String.join("\n", shape.paragraphs));
            if (shape.title && content.title == null) {
              content.title = String.join(" ", shape.paragraphs).replaceAll("\\s+", " ").strip();
            }
          }
        } else if (A.equals(ns)) {
          switch (name) {
            case "p" -> {
              String text = paragraph == null ? "" : paragraph.toString().strip();
              paragraph = null;
              Table table = tables.peek();
              if (text.isEmpty()) {
                break;
              }
              if (table != null && table.cell != null) {
                if (!table.cell.isEmpty()) {
                  table.cell.append(' ');
                }
                table.cell.append(text.replace('\n', ' '));
              } else if (!shapes.isEmpty()) {
                shapes.peek().paragraphs.add(text);
              } else {
                blocks.add(text);
              }
            }
            case "tc" -> {
              Table t = tables.peek();
              if (t != null && t.cells != null && t.cell != null) {
                t.cells.add(t.cell.toString().strip());
                t.cell = null;
              }
            }
            case "tr" -> {
              Table t = tables.peek();
              if (t != null && t.cells != null) {
                if (t.cells.stream().anyMatch(c -> !c.isEmpty())) {
                  t.rows.add(String.join(" | ", t.cells));
                }
                t.cells = null;
              }
            }
            case "tbl" -> {
              Table t = tables.pop();
              if (!t.rows.isEmpty()) {
                Table outer = tables.peek();
                if (outer != null && outer.cell != null) {
                  if (!outer.cell.isEmpty()) {
                    outer.cell.append(' ');
                  }
                  outer.cell.append(String.join("; ", t.rows));
                } else {
                  blocks.add(String.join("\n", t.rows));
                }
              }
            }
            default -> {}
          }
        }
      }
    }
    content.text = String.join("\n\n", blocks);
    return content;
  }
}
