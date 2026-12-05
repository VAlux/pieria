package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.CellBudget;
import dev.alvo.pieria.documents.read.support.SectionSplitter;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import org.apache.tika.exception.EncryptedDocumentException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.pdf.PDFParser;
import org.apache.tika.parser.pdf.PDFParserConfig;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * PDF ({@code .pdf}): one part per page that has text, labelled {@code page N}. A page longer than
 * the part size is split into consecutive parts sharing its page locator. Text is taken from
 * Tika's {@link PDFParser} directly (no AutoDetectParser, no ServiceLoader, so it also works in the
 * native image); OCR and image extraction are off, so a scanned PDF yields no parts. The title is the
 * document's metadata title; the date is its modified date, else its created date. Text Tika writes outside
 * the pages (bookmarks, embedded-file headers, form values) becomes one extra part labelled
 * {@code bookmarks and form fields}. A PDF that needs a user password is refused (the decryption
 * provider is deliberately not shipped); one with only an owner password is read.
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
    PageHandler handler = new PageHandler(new CellBudget(input.limits()));
    ParseContext context = new ParseContext();
    context.set(PDFParserConfig.class, TEXT_ONLY_CONFIG);
    try (InputStream in = new ByteArrayInputStream(input.bytes())) {
      new PDFParser().parse(in, handler, metadata, context);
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

  /**
   * Starts a page buffer at each {@code <div class="page">} and closes it at the matching
   * {@code </div>}; body text outside any page (bookmarks, embedded-file headers, form values that
   * Tika writes after the last page) goes to {@link #outside}. Every character is charged.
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
