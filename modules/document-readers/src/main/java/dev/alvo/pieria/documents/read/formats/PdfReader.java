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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSDocument;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSObjectKey;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.filter.Filter;
import org.apache.pdfbox.io.RandomAccessStreamCache;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDTransparencyGroup;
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
 * <p>A few kilobytes of compressed data can decode to gigabytes, and PDFBox decodes a stream whole
 * wherever it reads one. Before PDFBox sees the file, {@link PdfStreamScan} finds every stream in
 * its bytes and runs its filters into a counter that keeps nothing. It refuses a stream over
 * {@link ReadLimits#maxDecodedBytes()}, an object stream over
 * {@value PdfStreamScan#MAX_OBJECT_STREAM_BYTES} bytes, and a file over
 * {@link ReadLimits#maxTotalBytes()} decoded in all. The scan skips image XObjects other than
 * object streams; its javadoc lists what else it skips and refuses. Once the file is loaded, these
 * checks run before Tika extracts anything:
 *
 * <ul>
 *   <li>An encrypted file's streams, which the scan could not decrypt, are measured the same way.
 *   <li>The catalog's XMP metadata is measured whatever it claims to be. Over
 *       {@value #MAX_METADATA_BYTES} bytes it is left out, because Tika's time to parse it grows
 *       faster than its size.
 *   <li>Each page's content, with every Form XObject it reaches at any depth, is decoded again into a
 *       counter. A page over {@link ReadLimits#maxDecodedBytes()} is refused, because PDFBox parses a
 *       page's content into tokens and one string or operand list can fill memory.
 *   <li>Every font those pages and forms use is checked once, whatever {@code /Subtype} its streams
 *       claim. Its ToUnicode map, an embedded encoding CMap, a CID font's CIDToGIDMap and its font
 *       programs ({@code /FontFile}, {@code /FontFile2}, {@code /FontFile3}) are measured against
 *       the same limits. PDFBox decodes each of them whole when it loads the font.
 *   <li>A counting pass parses the pages without keeping their glyphs. PDFBox keeps every glyph of a
 *       page until the page ends, so it refuses a page that draws more than
 *       {@link ReadLimits#maxPageGlyphs()} glyphs, and a document whose glyphs outrun
 *       {@link ReadLimits#maxTextChars(long)} for its size. It also refuses a page that draws forms
 *       more than {@value #MAX_PAGE_FORM_DRAWS} times, and a document whose form draws, each
 *       charged the form's decoded size, pass {@link ReadLimits#maxTotalBytes()}. PDFBox parses a
 *       form again each time it draws one.
 * </ul>
 *
 * <p>What any pass holds at once is bounded by the per-stream and per-page limits. Measured worst
 * cases at the standard limits fit a 256 MB heap: 32 MB of one operand list, a dense 32 MB CMap and
 * a dense 8 MB object stream. Time is bounded but not short. A page drawing one 2 KB form 99,999
 * times stays inside every limit and takes about 35 seconds here (about 50 in review). Every pass
 * stops within milliseconds once its thread is interrupted, and leaves the interrupt set, so
 * cancelling the document stops it.
 *
 * <p>One gap is known and accepted, not fixed: an encrypted file's object streams. PDFBox decrypts
 * and decodes them while it loads the file, before any check here can measure them, so a small
 * encrypted file can still exhaust memory that way. Running out of memory is then caught at
 * {@code DocumentReaders.read}, which fails the document as unreadable, and that is a backstop, not
 * a guarantee.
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
      PdfStreamScan.check(input.bytes(), input.limits());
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
   * Tika's PDF parser, which checks the document it loaded before it extracts any text. An
   * encrypted document's streams are measured once PDFBox has decrypted them, since
   * {@link PdfStreamScan} could not. XMP metadata over {@value #MAX_METADATA_BYTES} bytes is
   * left out. Then {@link ContentMeasure} and {@link GlyphCounter} run. Tika reads an in-memory
   * stream through this overload.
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
        if (document.isEncrypted()) {
          measureDecrypted(document, input.limits());
        }
        leaveOutLargeMetadata(document, input.limits());
        Map<COSStream, Long> formSizes = new ContentMeasure(input.limits()).measure(document);
        new GlyphCounter(input, formSizes).writeText(document, Writer.nullWriter());
      } catch (IOException | RuntimeException e) {
        document.close();
        throw e;
      }
      return document;
    }
  }

  /**
   * Tika parses XMP metadata in time that grows faster than its size: 1 MB of it took about 4
   * seconds, and 8 MB did not finish in two minutes. Only the title and dates are read from it, and
   * the document information dictionary holds those too.
   */
  static final long MAX_METADATA_BYTES = 1L << 20;

  private static void leaveOutLargeMetadata(PDDocument document, ReadLimits limits) {
    COSDictionary catalog = document.getDocumentCatalog().getCOSObject();
    if (catalog.getDictionaryObject(COSName.METADATA) instanceof COSStream xmp
        && decodedSize(xmp, limits.maxDecodedBytes(), new PdfStreams.Counter(limits.maxDecodedBytes())) > MAX_METADATA_BYTES) {
      catalog.removeItem(COSName.METADATA);
    }
  }

  /** Every stream of an encrypted document, decrypted by PDFBox as it is loaded, measured as {@link PdfStreamScan} measures them. */
  private static void measureDecrypted(PDDocument document, ReadLimits limits) throws IOException {
    COSDocument cos = document.getDocument();
    long[] total = {0};
    for (COSObjectKey key : new ArrayList<>(cos.getXrefTable().keySet())) {
      PdfStreams.checkInterrupted();
      COSObject object = cos.getObjectFromPool(key);
      if (!(object.getObject() instanceof COSStream stream)) {
        continue;
      }
      boolean objectStream = COSName.OBJ_STM.equals(stream.getCOSName(COSName.TYPE))
          || (stream.containsKey(COSName.N) && stream.containsKey(COSName.FIRST));
      if (COSName.IMAGE.equals(stream.getCOSName(COSName.SUBTYPE)) && !objectStream) {
        continue; // Never decoded as text; a font stream claiming to be an image is measured by ContentMeasure.
      }
      long max = objectStream ? Math.min(PdfStreamScan.MAX_OBJECT_STREAM_BYTES, limits.maxDecodedBytes()) : limits.maxDecodedBytes();
      decodedSize(stream, max, new PdfStreams.Counter(max) {
        @Override
        void charged(int bytes) {
          total[0] += bytes;
          if (total[0] > limits.maxTotalBytes()) {
            throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
          }
        }
      });
    }
  }

  /**
   * What {@code stream} decodes to, counted by {@code counter}: the filters before any image codec
   * run in full. A stream PDFBox cannot decode counts as nothing.
   */
  private static long decodedSize(COSStream stream, long maxHeld, PdfStreams.Counter counter) {
    List<Filter> filters;
    try {
      filters = PdfStreams.beforeImageCodec(stream.getFilters());
    } catch (IOException e) {
      return 0;
    }
    try (InputStream raw = stream.createRawInputStream()) {
      PdfStreams.decode(raw, filters, stream, counter, maxHeld);
    } catch (IOException e) {
      // Unreadable raw data: counted as far as it went.
    }
    return counter.count();
  }

  /**
   * Measures what each page's content decodes to, without keeping it: the page's content streams
   * and every Form XObject its resources reach, at any depth. Each form is counted once per page, and
   * a form already seen is not walked again, which also ends cycles. The walk keeps its own stack,
   * so a long chain cannot overflow the thread's. These are the streams text extraction parses. It
   * never runs Type 3 glyph procedures or annotation appearances, and it skips images. A content
   * stream compressed with an image filter is refused, because decoding it would run an image codec.
   * Each form's decoded size is returned, so {@link GlyphCounter} can charge every time it is drawn.
   */
  private static final class ContentMeasure {
    private final long maxPage;
    private final long maxTotal;
    private final Map<COSStream, Long> formSizes = new IdentityHashMap<>();
    private final Set<COSDictionary> fontsSeen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<COSStream> fontStreamsSeen = Collections.newSetFromMap(new IdentityHashMap<>());
    private long onPage;
    private long total;
    private long fontTotal;

    ContentMeasure(ReadLimits limits) {
      this.maxPage = limits.maxDecodedBytes();
      this.maxTotal = limits.maxTotalBytes();
    }

    Map<COSStream, Long> measure(PDDocument document) throws IOException {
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
          forms(resources.getCOSObject());
        }
      }
      return formSizes;
    }

    private void forms(COSDictionary pageResources) throws IOException {
      Set<COSStream> seen = Collections.newSetFromMap(new IdentityHashMap<>());
      Deque<COSDictionary> pending = new ArrayDeque<>();
      pending.push(pageResources);
      while (!pending.isEmpty()) {
        COSDictionary held = pending.pop();
        fonts(held);
        COSDictionary xobjects = held.getCOSDictionary(COSName.XOBJECT);
        if (xobjects == null) {
          continue;
        }
        for (COSName name : xobjects.keySet()) {
          if (xobjects.getDictionaryObject(name) instanceof COSStream form
              && COSName.FORM.equals(form.getCOSName(COSName.SUBTYPE))
              && seen.add(form)) {
            formSizes.put(form, measure(form));
            COSDictionary resources = form.getCOSDictionary(COSName.RESOURCES);
            if (resources != null) {
              pending.push(resources);
            }
          }
        }
      }
    }

    /**
     * Every font in {@code resources}, once per document: its ToUnicode map, an embedded encoding
     * CMap, a CID font's CIDToGIDMap and every font program. PDFBox decodes each whole when the
     * font loads, whatever the stream's {@code /Subtype} says, so each is measured here whatever it
     * claims to be, against {@link ReadLimits#maxDecodedBytes()} and, together,
     * {@link ReadLimits#maxTotalBytes()}.
     */
    private void fonts(COSDictionary resources) {
      COSDictionary fonts = resources.getCOSDictionary(COSName.FONT);
      if (fonts == null) {
        return;
      }
      for (COSName name : fonts.keySet()) {
        if (!(fonts.getDictionaryObject(name) instanceof COSDictionary font) || !fontsSeen.add(font)) {
          continue;
        }
        fontStream(font.getDictionaryObject(COSName.TO_UNICODE));
        fontStream(font.getDictionaryObject(COSName.ENCODING));
        fontPrograms(font);
        if (font.getDictionaryObject(COSName.DESCENDANT_FONTS) instanceof COSArray descendants) {
          for (int i = 0; i < descendants.size(); i++) {
            if (descendants.getObject(i) instanceof COSDictionary descendant) {
              fontStream(descendant.getDictionaryObject(COSName.CID_TO_GID_MAP));
              fontPrograms(descendant);
            }
          }
        }
      }
    }

    private void fontPrograms(COSDictionary font) {
      if (font.getDictionaryObject(COSName.FONT_DESC) instanceof COSDictionary descriptor) {
        fontStream(descriptor.getDictionaryObject(COSName.FONT_FILE));
        fontStream(descriptor.getDictionaryObject(COSName.FONT_FILE2));
        fontStream(descriptor.getDictionaryObject(COSName.FONT_FILE3));
      }
    }

    private void fontStream(COSBase value) {
      if (!(value instanceof COSStream stream) || !fontStreamsSeen.add(stream)) {
        return;
      }
      decodedSize(stream, maxPage, new PdfStreams.Counter(maxPage) {
        @Override
        void charged(int bytes) {
          fontTotal += bytes;
          if (fontTotal > maxTotal) {
            throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
          }
        }
      });
    }

    private long measure(COSStream stream) throws IOException {
      if (PdfStreams.hasImageFilter(stream.getFilters())) {
        throw new UnreadableDocumentException(UNREADABLE_MESSAGE);
      }
      List<Filter> filters = PdfStreams.filters(stream.getFilters());
      PdfStreams.Counter counter = new PdfStreams.Counter(Long.MAX_VALUE) {
        @Override
        void charged(int bytes) {
          onPage += bytes;
          total += bytes;
          if (onPage > maxPage || total > maxTotal) {
            throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
          }
        }
      };
      try (InputStream raw = stream.createRawInputStream()) {
        PdfStreams.decode(raw, filters, stream, counter, maxPage);
      }
      return counter.count();
    }
  }

  /**
   * A form drawn costs PDFBox about 3 microseconds even when it draws nothing, and forms that each
   * draw the next ten times reach a million draws in seven levels and a few kilobytes. 100,000 draws
   * on one page take about a third of a second.
   */
  static final int MAX_PAGE_FORM_DRAWS = 100_000;

  /** Charged for every form drawn, however small, against the document's parse budget. */
  private static final long MIN_DRAW_CHARGE = 64;

  /**
   * Counts the glyphs each page draws without keeping them: a page over
   * {@link ReadLimits#maxPageGlyphs()} is too large, and every glyph is charged to a
   * {@link CellBudget} for the file, as the extracted characters will be. Every form drawn is counted
   * too. A page drawing more than {@value #MAX_PAGE_FORM_DRAWS} is refused, and each draw charges
   * the form's decoded size, at least {@value #MIN_DRAW_CHARGE} bytes, against
   * {@link ReadLimits#maxTotalBytes()} for the document, since PDFBox parses a form again each time
   * it draws it. The pass stops once its thread is interrupted.
   */
  private static final class GlyphCounter extends PDFTextStripper {
    private final int maxPageGlyphs;
    private final long maxParsed;
    private final CellBudget budget;
    private final Map<COSStream, Long> formSizes;
    private int onPage;
    private int drawsOnPage;
    private long parsed;

    GlyphCounter(ReadInput input, Map<COSStream, Long> formSizes) {
      this.maxPageGlyphs = input.limits().maxPageGlyphs();
      this.maxParsed = input.limits().maxTotalBytes();
      this.budget = new CellBudget(input);
      this.formSizes = formSizes;
    }

    @Override
    protected void startPage(PDPage page) {
      onPage = 0;
      drawsOnPage = 0;
      PdfStreams.checkInterrupted();
    }

    @Override
    public void showForm(PDFormXObject form) throws IOException {
      drawn(form);
      super.showForm(form);
    }

    @Override
    public void showTransparencyGroup(PDTransparencyGroup group) throws IOException {
      drawn(group);
      super.showTransparencyGroup(group);
    }

    private void drawn(PDFormXObject form) {
      PdfStreams.checkInterrupted();
      parsed += Math.max(MIN_DRAW_CHARGE, formSizes.getOrDefault(form.getCOSObject(), 0L));
      if (++drawsOnPage > MAX_PAGE_FORM_DRAWS || parsed > maxParsed) {
        throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
      }
    }

    @Override
    protected void processTextPosition(TextPosition text) {
      if (++onPage > maxPageGlyphs) {
        throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
      }
      if ((onPage & 0xfff) == 0) {
        PdfStreams.checkInterrupted();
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
