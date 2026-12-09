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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Writer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.filter.Filter;
import org.apache.pdfbox.filter.FilterFactory;
import org.apache.pdfbox.io.RandomAccessStreamCache;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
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
 * <p>A few kilobytes of compressed content can decode to gigabytes, and PDFBox decodes a page's
 * content whole and parses it into tokens before anything is drawn, so one huge string or operand
 * list exhausts memory during parsing. Before Tika extracts anything, two passes run over the
 * loaded document. The first decodes each page's content streams, and the Form XObjects its
 * resources reach, into a counter that keeps none of the decoded bytes. It refuses a page whose
 * content decodes to more than {@link ReadLimits#maxPageContentBytes()} and a document whose pages
 * together decode to more than {@link ReadLimits#maxTotalBytes()}. Only then does the second pass
 * parse the pages: PDFBox keeps every glyph of a page until the page ends, so it refuses a page that
 * draws more than {@link ReadLimits#maxPageGlyphs()} glyphs, and a document whose glyphs outrun
 * {@link ReadLimits#maxTextChars(long)} for its size. The second pass keeps no glyphs. What its
 * parsing holds at once is bounded by the first pass's per-page limit.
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
      if (handler.refusal != null) {
        throw new UnreadableDocumentException(handler.refusal.getMessage(), e);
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
   * Tika's PDF parser, which checks the document it loaded with {@link ContentMeasure} and then
   * {@link GlyphCounter} before it extracts any text. Tika reads an in-memory stream through this
   * overload.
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
        new ContentMeasure(input.limits()).measure(document);
        new GlyphCounter(input).writeText(document, Writer.nullWriter());
      } catch (IOException | RuntimeException e) {
        document.close();
        throw e;
      }
      return document;
    }
  }

  /**
   * Measures what each page's content decodes to without keeping it. It counts the page's content
   * streams and every Form XObject its resources reach, recursively. Each form is counted once per
   * page, and the walk stops at the depth past which PDFBox skips forms. These are the streams text
   * extraction parses. It never runs Type 3 glyph procedures or annotation appearances, and it
   * skips images. A stream is decoded filter by filter into a counter rather than through
   * {@link COSStream#createInputStream()}, which would decode it whole into memory first. A filter
   * chain's intermediate result is held, and refused past the page limit. Only the filters a content
   * stream can carry are run: a content stream compressed with an image filter is refused, because
   * decoding it would run an image codec. Data that fails to decode is counted up to the failure,
   * and parsing meets the same failure later.
   */
  private static final class ContentMeasure {
    /** PDFBox skips a form nested deeper than this when it draws one. */
    private static final int MAX_FORM_DEPTH = 50;

    private static final Set<COSName> CONTENT_FILTERS =
        Set.of(
            COSName.FLATE_DECODE,
            COSName.FLATE_DECODE_ABBREVIATION,
            COSName.LZW_DECODE,
            COSName.LZW_DECODE_ABBREVIATION,
            COSName.ASCII_HEX_DECODE,
            COSName.ASCII_HEX_DECODE_ABBREVIATION,
            COSName.ASCII85_DECODE,
            COSName.ASCII85_DECODE_ABBREVIATION,
            COSName.RUN_LENGTH_DECODE,
            COSName.RUN_LENGTH_DECODE_ABBREVIATION,
            COSName.CRYPT);

    private final long maxPage;
    private final long maxTotal;
    private long onPage;
    private long total;

    ContentMeasure(ReadLimits limits) {
      this.maxPage = limits.maxPageContentBytes();
      this.maxTotal = limits.maxTotalBytes();
    }

    void measure(PDDocument document) throws IOException {
      for (PDPage page : document.getPages()) {
        onPage = 0;
        COSBase contents = page.getCOSObject().getDictionaryObject(COSName.CONTENTS);
        if (contents instanceof COSStream stream) {
          measure(stream);
        } else if (contents instanceof COSArray array) {
          for (int i = 0; i < array.size(); i++) {
            if (array.getObject(i) instanceof COSStream stream) {
              measure(stream);
            }
          }
        }
        PDResources resources = page.getResources();
        if (resources != null) {
          forms(resources.getCOSObject(), Collections.newSetFromMap(new IdentityHashMap<>()), 1);
        }
      }
    }

    private void forms(COSDictionary resources, Set<COSStream> seen, int depth) throws IOException {
      if (resources == null || depth > MAX_FORM_DEPTH) {
        return;
      }
      COSDictionary xobjects = resources.getCOSDictionary(COSName.XOBJECT);
      if (xobjects == null) {
        return;
      }
      for (COSName name : xobjects.keySet()) {
        if (xobjects.getDictionaryObject(name) instanceof COSStream form
            && COSName.FORM.equals(form.getCOSName(COSName.SUBTYPE))
            && seen.add(form)) {
          measure(form);
          forms(form.getCOSDictionary(COSName.RESOURCES), seen, depth + 1);
        }
      }
    }

    private void measure(COSStream stream) throws IOException {
      List<Filter> filters = filters(stream);
      OutputStream counter = new Counter();
      try (InputStream raw = stream.createRawInputStream()) {
        InputStream in = raw;
        for (int i = 0; i < filters.size(); i++) {
          if (i == filters.size() - 1) {
            filters.get(i).decode(in, counter, stream, i);
            return;
          }
          Held held = new Held(maxPage);
          filters.get(i).decode(in, held, stream, i);
          in = held.toInputStream();
        }
        in.transferTo(counter);
      } catch (IOException e) {
        // Broken data: what decoded is counted, and parsing meets the same failure.
      }
    }

    /** The stream's filters, once each in order as PDFBox applies them; refused if any is not a content filter. */
    private static List<Filter> filters(COSStream stream) throws IOException {
      COSBase named = stream.getFilters();
      List<COSName> names = new ArrayList<>();
      if (named instanceof COSName name) {
        names.add(name);
      } else if (named instanceof COSArray array) {
        for (int i = 0; i < array.size(); i++) {
          if (!(array.getObject(i) instanceof COSName name)) {
            throw new UnreadableDocumentException(UNREADABLE_MESSAGE);
          }
          names.add(name);
        }
      }
      Set<Filter> filters = new LinkedHashSet<>();
      for (COSName name : names) {
        if (!CONTENT_FILTERS.contains(name)) {
          throw new UnreadableDocumentException(UNREADABLE_MESSAGE);
        }
        filters.add(FilterFactory.INSTANCE.getFilter(name));
      }
      return List.copyOf(filters);
    }

    private void charge(int bytes) {
      onPage += bytes;
      total += bytes;
      if (onPage > maxPage || total > maxTotal) {
        throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
      }
    }

    /** Counts what is written to it and keeps none of it. */
    private final class Counter extends OutputStream {
      @Override
      public void write(int b) {
        charge(1);
      }

      @Override
      public void write(byte[] b, int off, int len) {
        charge(len);
      }
    }

    /** One stage of a filter chain, held for the next and refused past the page limit. */
    private static final class Held extends ByteArrayOutputStream {
      private final long max;

      Held(long max) {
        this.max = max;
      }

      @Override
      public synchronized void write(int b) {
        check(1);
        super.write(b);
      }

      @Override
      public synchronized void write(byte[] b, int off, int len) {
        check(len);
        super.write(b, off, len);
      }

      private void check(int more) {
        if ((long) count + more > max) {
          throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
        }
      }

      InputStream toInputStream() {
        return new ByteArrayInputStream(buf, 0, count);
      }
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
    UnreadableDocumentException refusal;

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
        refusal = e;
        throw new IllegalStateException(e.getMessage(), e);
      }
      target.append(text);
    }
  }
}
