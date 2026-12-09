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
import dev.alvo.pieria.documents.read.support.SectionSplitter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import org.apache.pdfbox.io.RandomAccessStreamCache;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.tika.exception.EncryptedDocumentException;
import org.apache.tika.extractor.EmbeddedDocumentExtractor;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.EmptyParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.parser.pdf.PDFParser;
import org.apache.tika.parser.pdf.PDFParserConfig;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * PDF ({@code .pdf}): one part per page that has text, labelled {@code page N}. A page longer than
 * the part size is split into consecutive parts sharing its page locator. Text is taken from
 * Tika's {@link PDFParser} directly (no AutoDetectParser, no ServiceLoader, so it also works in the
 * native image); OCR and image extraction are off, so a scanned PDF yields no parts. Files attached
 * to the PDF are not read: the parse context names an extractor that declines every embedded
 * document and {@link EmptyParser} as the parser for them, since with neither Tika would build an
 * AutoDetectParser of its own. The title is the document's metadata title; the date is its modified
 * date, else its created date. Text Tika writes outside the pages (bookmarks, form values) becomes
 * one extra part labelled {@code bookmarks and form fields}. A PDF that needs a user password is refused (the decryption
 * provider is deliberately not shipped); one with only an owner password is read.
 *
 * <p>PDFBox keeps every glyph of a page in memory until the page ends, and a few kilobytes of
 * compressed content can draw millions of them. So before Tika extracts anything, a counting pass
 * over the loaded document refuses a page that draws more than {@link ReadLimits#maxPageGlyphs()}
 * glyphs, and a document whose glyphs outrun {@link ReadLimits#maxTextChars(long)} for its size;
 * that pass keeps nothing.
 */
public final class PdfReader implements DocumentReader {

  static final String ENCRYPTED_MESSAGE = "password-protected PDFs aren't supported yet";
  private static final String UNREADABLE_MESSAGE = "the file could not be read";

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "pdf",
          "PDF document",
          List.of("pdf"),
          List.of("application/pdf"),
          "application/pdf",
          true);

  private static final PDFParserConfig TEXT_ONLY_CONFIG = textOnlyConfig();

  private static PDFParserConfig textOnlyConfig() {
    PDFParserConfig config = new PDFParserConfig();
    // Only the PDF's existing text, not rendered pages or OCR. Keeping those paths disabled also
    // keeps PDFBox away from AWT image code, which GraalVM native-image does not support on macOS.
    config.setOcrStrategy(PDFParserConfig.OCR_STRATEGY.NO_OCR);
    config.setImageStrategy(PDFParserConfig.IMAGE_STRATEGY.NONE);
    config.setExtractInlineImages(false);
    return config;
  }

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    return probe.startsWithAscii("%PDF-");
  }

  @Override
  public boolean signatureOnly() {
    return true;
  }

  @Override
  public ReadDocument read(ReadInput input) {
    Metadata metadata = new Metadata();
    PageHandler handler = new PageHandler(new CellBudget(input));
    ParseContext context = new ParseContext();
    context.set(PDFParserConfig.class, TEXT_ONLY_CONFIG);
    context.set(EmbeddedDocumentExtractor.class, NoEmbeddedDocuments.INSTANCE);
    context.set(Parser.class, EmptyParser.INSTANCE);
    try (InputStream in = new ByteArrayInputStream(input.bytes())) {
      new GlyphBoundedParser(input).parse(in, handler, metadata, context);
    } catch (UnreadableDocumentException e) {
      throw e;
    } catch (EncryptedDocumentException e) {
      throw new UnreadableDocumentException(ENCRYPTED_MESSAGE, e);
    } catch (Exception | LinkageError | StackOverflowError e) {
      if (handler.tooLarge) {
        throw new UnreadableDocumentException(CellBudget.TOO_LARGE, e);
      }
      throw new UnreadableDocumentException(UNREADABLE_MESSAGE, e);
    }
    return new ReadDocument(
        title(metadata),
        date(metadata),
        parts(handler.pages, handler.outside.toString(), input.limits().maxPartChars()));
  }

  private static List<ReadPart> parts(List<String> pages, String outside, int maxPartChars) {
    List<ReadPart> parts = new ArrayList<>();
    for (int i = 0; i < pages.size(); i++) {
      int number = i + 1;
      String text = pages.get(i).strip();
      if (text.isEmpty()) {
        continue;
      }
      for (String piece : SectionSplitter.pack(text, maxPartChars)) {
        if (!piece.isBlank()) {
          LinkedHashMap<String, Object> locator = new LinkedHashMap<>();
          locator.put("page", number);
          parts.add(new ReadPart(locator, "page " + number, piece.strip()));
        }
      }
    }
    String extra = outside.strip();
    for (String piece : SectionSplitter.pack(extra, maxPartChars)) {
      if (!piece.isBlank()) {
        LinkedHashMap<String, Object> locator = new LinkedHashMap<>();
        locator.put("section", "outline and forms");
        parts.add(new ReadPart(locator, "bookmarks and form fields", piece.strip()));
      }
    }
    return parts;
  }

  private static String title(Metadata metadata) {
    String title = metadata.get(TikaCoreProperties.TITLE);
    if (title == null || title.isBlank()) {
      return null;
    }
    return ReadPart.capName(title.strip());
  }

  private static Instant date(Metadata metadata) {
    Date modified = metadata.getDate(TikaCoreProperties.MODIFIED);
    Date date = modified != null ? modified : metadata.getDate(TikaCoreProperties.CREATED);
    return date == null ? null : date.toInstant();
  }

  /** Declines every embedded document, so none is parsed and no parser is ever built for one. */
  private enum NoEmbeddedDocuments implements EmbeddedDocumentExtractor {
    INSTANCE;

    @Override
    public boolean shouldParseEmbedded(Metadata metadata) {
      return false;
    }

    @Override
    public void parseEmbedded(InputStream stream, ContentHandler handler, Metadata metadata, boolean outputHtml) {
      // Never asked: shouldParseEmbedded declines everything.
    }
  }

  /**
   * Tika's PDF parser, which checks the document it loaded with {@link GlyphCounter} before it
   * extracts any text. Tika reads an in-memory stream through this overload.
   */
  private static final class GlyphBoundedParser extends PDFParser {
    private final transient ReadInput input;

    GlyphBoundedParser(ReadInput input) {
      this.input = input;
    }

    @Override
    protected PDDocument getPDDocument(
        InputStream stream,
        String password,
        RandomAccessStreamCache.StreamCacheCreateFunction streamCache,
        Metadata metadata,
        ParseContext context)
        throws IOException {
      PDDocument document = super.getPDDocument(stream, password, streamCache, metadata, context);
      try {
        new GlyphCounter(input).writeText(document, Writer.nullWriter());
      } catch (IOException | RuntimeException e) {
        document.close();
        throw e;
      }
      return document;
    }
  }

  /**
   * Counts the glyphs each page draws without keeping them: a page over
   * {@link ReadLimits#maxPageGlyphs()} is too large, and every glyph is charged to a
   * {@link CellBudget} for the file, as the extracted characters will be.
   */
  private static final class GlyphCounter extends PDFTextStripper {
    private final int maxPageGlyphs;
    private final CellBudget budget;
    private int onPage;

    GlyphCounter(ReadInput input) {
      this.maxPageGlyphs = input.limits().maxPageGlyphs();
      this.budget = new CellBudget(input);
    }

    @Override
    protected void startPage(PDPage page) {
      onPage = 0;
    }

    @Override
    protected void processTextPosition(TextPosition text) {
      if (++onPage > maxPageGlyphs) {
        throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
      }
      budget.chars(1);
    }
  }

  /**
   * Starts a page buffer at each {@code <div class="page">} and closes it at the matching
   * {@code </div>}; body text outside any page (bookmarks and form values that Tika writes after the
   * last page) goes to {@link #outside}. Every character is charged.
   */
  private static final class PageHandler extends DefaultHandler {
    final List<String> pages = new ArrayList<>();
    final StringBuilder outside = new StringBuilder();
    final CellBudget budget;
    StringBuilder page;
    int divDepth;
    boolean inBody;
    boolean tooLarge;

    PageHandler(CellBudget budget) {
      this.budget = budget;
    }

    @Override
    public void startElement(String uri, String localName, String qName, Attributes atts) {
      if ("body".equals(localName)) {
        inBody = true;
      } else if ("div".equals(localName)) {
        if (page != null) {
          divDepth++;
        } else if ("page".equals(atts.getValue("class"))) {
          page = new StringBuilder();
          divDepth = 1;
        }
      }
    }

    @Override
    public void endElement(String uri, String localName, String qName) {
      if ("div".equals(localName) && page != null && --divDepth == 0) {
        pages.add(page.toString());
        page = null;
      } else if ("p".equals(localName) || "br".equals(localName)) {
        append("\n");
      }
    }

    @Override
    public void characters(char[] ch, int start, int length) {
      append(new String(ch, start, length));
    }

    @Override
    public void ignorableWhitespace(char[] ch, int start, int length) {
      characters(ch, start, length);
    }

    private void append(String text) {
      StringBuilder target = page != null ? page : inBody ? outside : null;
      if (target == null) {
        return;
      }
      try {
        budget.chars(text.length());
      } catch (UnreadableDocumentException e) {
        tooLarge = true;
        throw new IllegalStateException(e.getMessage(), e);
      }
      target.append(text);
    }
  }
}
