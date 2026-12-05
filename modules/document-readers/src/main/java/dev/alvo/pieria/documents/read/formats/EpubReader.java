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
import dev.alvo.pieria.documents.read.support.DocumentDates;
import dev.alvo.pieria.documents.read.support.SafeXml;
import dev.alvo.pieria.documents.read.support.SafeZip;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/**
 * E-books ({@code .epub}): the package's spine gives the chapter order, each chapter is a web page
 * read as Markdown, and every heading section of a chapter is one part. A book whose
 * {@code encryption.xml} protects anything other than fonts is refused as DRM.
 */
public final class EpubReader implements DocumentReader {

  private static final String MIMETYPE = "application/epub+zip";
  private static final String DC = "http://purl.org/dc/elements/1.1/";
  private static final String ENCRYPTION = "META-INF/encryption.xml";
  private static final String CONTAINER = "META-INF/container.xml";
  private static final Set<String> FONT_EXTENSIONS =
      Set.of("ttf", "otf", "woff", "woff2", "ttc", "eot");
  private static final Pattern FIRST_HEADING = Pattern.compile("(?m)^#{1,6}[ \\t]+(.+?)[ \\t]*$");

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "epub", "E-book", List.of("epub"), List.of(MIMETYPE), MIMETYPE, false);

  private record Item(String href, String mediaType, String properties) {}

  private record Itemref(String idref, boolean linear) {}

  private record Opf(
      String title,
      String date,
      String modified,
      Map<String, Item> manifest,
      List<Itemref> spine,
      String tocId) {}

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    if (!probe.isZip() || probe.zipEntries().isEmpty() || !"mimetype".equals(probe.zipEntries().get(0))) {
      return false;
    }
    String text = probe.zipEntryText("mimetype");
    return text != null && MIMETYPE.equals(text.strip());
  }

  @Override
  public boolean signatureOnly() {
    return true;
  }

  @Override
  public ReadDocument read(ReadInput input) {
    ReadLimits limits = input.limits();
    SafeZip zip = SafeZip.open(input.bytes(), limits);
    rejectDrm(zip.bytes(ENCRYPTION));
    String opfPath = packagePath(zip);
    byte[] opfBytes = zip.bytes(opfPath);
    if (opfBytes == null) {
      throw new UnreadableDocumentException("the file could not be read");
    }
    Opf opf = parseOpf(opfBytes, limits);
    String folder = folderOf(opfPath);
    Map<String, String> names = tocNames(zip, opf, folder);

    List<ReadPart> parts = new ArrayList<>();
    CellBudget budget = new CellBudget(limits);
    Set<String> seen = new HashSet<>();
    int number = 0;
    for (Itemref ref : opf.spine()) {
      Item item = opf.manifest().get(ref.idref());
      if (!ref.linear() || item == null || !isHtml(item)) {
        continue;
      }
      String path = resolve(folder, item.href());
      byte[] bytes = path == null || !seen.add(path) ? null : zip.bytes(path);
      if (bytes == null) {
        continue;
      }
      number++;
      String markdown = HtmlReader.markdown(Jsoup.parse(HtmlReader.decode(bytes)));
      budget.chars(markdown.length());
      if (markdown.isBlank()) {
        continue;
      }
      String fallback = "chapter " + number;
      String name = chapterName(names.get(path), markdown, fallback);
      String prefix = name.equals(fallback) ? fallback : fallback + " — " + name;
      parts.addAll(HtmlReader.sections(markdown, Map.of("chapter", name), prefix, limits));
    }
    Instant date = DocumentDates.parse(opf.modified());
    if (date == null) {
      date = DocumentDates.parse(opf.date());
    }
    String title = opf.title() == null || opf.title().isBlank() ? null : opf.title().strip();
    return new ReadDocument(title, date, parts);
  }

  private static String chapterName(String fromToc, String markdown, String fallback) {
    String name = fromToc;
    if (name == null || name.isBlank()) {
      Matcher heading = FIRST_HEADING.matcher(markdown);
      name = heading.find() ? heading.group(1) : null;
    }
    return name == null || name.isBlank() ? fallback : ReadPart.capName(name.strip());
  }

  /** Anything other than an embedded font in {@code encryption.xml} means the text is encrypted. */
  private static void rejectDrm(byte[] xml) {
    if (xml == null) {
      return;
    }
    try {
      XMLStreamReader r = SafeXml.open(xml);
      while (r.hasNext()) {
        if (r.next() == XMLStreamConstants.START_ELEMENT
            && "CipherReference".equals(r.getLocalName())
            && !isFont(r.getAttributeValue(null, "URI"))) {
          throw new UnreadableDocumentException("this EPUB is protected by DRM");
        }
      }
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
  }

  private static boolean isFont(String uri) {
    if (uri == null) {
      return false;
    }
    int dot = uri.lastIndexOf('.');
    return dot >= 0 && FONT_EXTENSIONS.contains(uri.substring(dot + 1).toLowerCase(Locale.ROOT));
  }

  private static String packagePath(SafeZip zip) {
    byte[] container = zip.bytes(CONTAINER);
    if (container == null) {
      throw new UnreadableDocumentException("the file could not be read");
    }
    try {
      XMLStreamReader r = SafeXml.open(container);
      while (r.hasNext()) {
        if (r.next() == XMLStreamConstants.START_ELEMENT && "rootfile".equals(r.getLocalName())) {
          String path = resolve("", r.getAttributeValue(null, "full-path"));
          if (path != null) {
            return path;
          }
        }
      }
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
    throw new UnreadableDocumentException("the file could not be read");
  }

  private static Opf parseOpf(byte[] xml, ReadLimits limits) {
    Map<String, Item> manifest = new LinkedHashMap<>();
    List<Itemref> spine = new ArrayList<>();
    String title = null;
    String date = null;
    String modified = null;
    String tocId = null;
    try {
      XMLStreamReader r = SafeXml.open(xml);
      while (r.hasNext()) {
        if (r.next() != XMLStreamConstants.START_ELEMENT) {
          continue;
        }
        switch (r.getLocalName()) {
          case "title" -> {
            if (title == null && DC.equals(r.getNamespaceURI())) {
              title = r.getElementText();
            }
          }
          case "date" -> {
            if (date == null && DC.equals(r.getNamespaceURI())) {
              date = r.getElementText();
            }
          }
          case "meta" -> {
            if (modified == null && "dcterms:modified".equals(r.getAttributeValue(null, "property"))) {
              modified = r.getElementText();
            }
          }
          case "item" -> {
            String id = r.getAttributeValue(null, "id");
            String href = r.getAttributeValue(null, "href");
            if (id != null && href != null) {
              manifest.put(
                  id,
                  new Item(
                      href,
                      r.getAttributeValue(null, "media-type"),
                      r.getAttributeValue(null, "properties")));
            }
          }
          case "spine" -> tocId = r.getAttributeValue(null, "toc");
          case "itemref" -> {
            String idref = r.getAttributeValue(null, "idref");
            if (idref != null) {
              spine.add(new Itemref(idref, !"no".equalsIgnoreCase(r.getAttributeValue(null, "linear"))));
            }
          }
          default -> {}
        }
        if (manifest.size() > limits.maxZipEntries() || spine.size() > limits.maxZipEntries()) {
          throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
        }
      }
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
    return new Opf(title, date, modified, manifest, spine, tocId);
  }

  /** Zip path of a chapter file to its table-of-contents name: the EPUB 3 nav, then the EPUB 2 NCX. */
  private static Map<String, String> tocNames(SafeZip zip, Opf opf, String opfFolder) {
    Map<String, String> names = new LinkedHashMap<>();
    for (Item item : opf.manifest().values()) {
      if (item.properties() != null && List.of(item.properties().split("\\s+")).contains("nav")) {
        String path = resolve(opfFolder, item.href());
        byte[] bytes = path == null ? null : zip.bytes(path);
        if (bytes != null) {
          navNames(bytes, folderOf(path), names);
        }
      }
    }
    for (Map.Entry<String, Item> entry : opf.manifest().entrySet()) {
      Item item = entry.getValue();
      boolean ncx =
          entry.getKey().equals(opf.tocId()) || "application/x-dtbncx+xml".equals(item.mediaType());
      String path = ncx ? resolve(opfFolder, item.href()) : null;
      byte[] bytes = path == null ? null : zip.bytes(path);
      if (bytes != null) {
        ncxNames(bytes, folderOf(path), names);
      }
    }
    return names;
  }

  /** The nav document is XHTML, so like a chapter it is read as a web page, not as strict XML. */
  private static void navNames(byte[] bytes, String folder, Map<String, String> names) {
    Document page = Jsoup.parse(HtmlReader.decode(bytes));
    Element toc = null;
    for (Element nav : page.select("nav")) {
      if (toc == null) {
        toc = nav;
      }
      if (List.of(nav.attr("epub:type").split("\\s+")).contains("toc")) {
        toc = nav;
        break;
      }
    }
    if (toc == null) {
      return;
    }
    for (Element link : toc.select("a[href]")) {
      String path = resolve(folder, link.attr("href"));
      String name = link.text().strip();
      if (path != null && !name.isEmpty()) {
        names.putIfAbsent(path, name);
      }
    }
  }

  private static void ncxNames(byte[] xml, String folder, Map<String, String> names) {
    try {
      XMLStreamReader r = SafeXml.open(xml);
      List<String> labels = new ArrayList<>();
      while (r.hasNext()) {
        int event = r.next();
        if (event == XMLStreamConstants.START_ELEMENT) {
          switch (r.getLocalName()) {
            case "navPoint" -> labels.add(null);
            case "text" -> {
              if (!labels.isEmpty()) {
                labels.set(labels.size() - 1, r.getElementText().strip());
              }
            }
            case "content" -> {
              String label = labels.isEmpty() ? null : labels.get(labels.size() - 1);
              String path = resolve(folder, r.getAttributeValue(null, "src"));
              if (label != null && !label.isEmpty() && path != null) {
                names.putIfAbsent(path, label);
              }
            }
            default -> {}
          }
        } else if (event == XMLStreamConstants.END_ELEMENT
            && "navPoint".equals(r.getLocalName())
            && !labels.isEmpty()) {
          labels.remove(labels.size() - 1);
        }
      }
    } catch (XMLStreamException | UnreadableDocumentException brokenToc) {
      // Names only refine labels; the chapter's own heading or number still names it.
    }
  }

  private static boolean isHtml(Item item) {
    if (item.mediaType() != null) {
      return item.mediaType().toLowerCase(Locale.ROOT).contains("html");
    }
    String href = item.href().toLowerCase(Locale.ROOT);
    return href.endsWith(".xhtml") || href.endsWith(".html") || href.endsWith(".htm");
  }

  private static String folderOf(String path) {
    int slash = path.lastIndexOf('/');
    return slash < 0 ? "" : path.substring(0, slash + 1);
  }

  /**
   * A reference from a file in {@code folder} as a path inside the zip, percent-decoded, without
   * its fragment; null when it is empty or climbs out of the package.
   */
  private static String resolve(String folder, String reference) {
    if (reference == null) {
      return null;
    }
    String path;
    try {
      path = URI.create(reference).getPath();
    } catch (IllegalArgumentException notAUri) {
      int hash = reference.indexOf('#');
      path = hash < 0 ? reference : reference.substring(0, hash);
    }
    if (path == null || path.isEmpty()) {
      return null;
    }
    String full = path.startsWith("/") ? path.substring(1) : folder + path;
    List<String> segments = new ArrayList<>();
    for (String segment : full.split("/")) {
      if (segment.isEmpty() || segment.equals(".")) {
        continue;
      }
      if (segment.equals("..")) {
        if (segments.isEmpty()) {
          return null;
        }
        segments.remove(segments.size() - 1);
      } else {
        segments.add(segment);
      }
    }
    return segments.isEmpty() ? null : String.join("/", segments);
  }
}
