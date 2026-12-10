package dev.alvo.pieria.documents.read;

import dev.alvo.pieria.documents.read.formats.DelimitedTextReader;
import dev.alvo.pieria.documents.read.formats.DocxReader;
import dev.alvo.pieria.documents.read.formats.EpubReader;
import dev.alvo.pieria.documents.read.formats.HtmlReader;
import dev.alvo.pieria.documents.read.formats.MarkdownReader;
import dev.alvo.pieria.documents.read.formats.OdpReader;
import dev.alvo.pieria.documents.read.formats.OdsReader;
import dev.alvo.pieria.documents.read.formats.OdtReader;
import dev.alvo.pieria.documents.read.formats.PdfReader;
import dev.alvo.pieria.documents.read.formats.PlainTextReader;
import dev.alvo.pieria.documents.read.formats.PptxReader;
import dev.alvo.pieria.documents.read.formats.RtfReader;
import dev.alvo.pieria.documents.read.formats.XlsxReader;
import java.net.URI;
import java.util.List;
import java.util.Locale;

/** The registry: chooses the reader for a dropped file, a fetched link or pasted text. */
public final class DocumentReaders {

  static final String LEGACY_OFFICE_MESSAGE =
      "old Office files (.doc, .xls, .ppt) and password-protected Office files aren't supported yet";
  private static final byte[] OLE = {
    (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1
  };

  private final List<DocumentReader> readers;

  public DocumentReaders(List<DocumentReader> readers) {
    this.readers = List.copyOf(readers);
  }

  /** The built-in readers in detection order; each format's task adds its line here. */
  public static DocumentReaders standard() {
    return new DocumentReaders(
        List.of(
            new PdfReader(),
            new PlainTextReader(),
            new MarkdownReader(),
            DelimitedTextReader.csv(),
            DelimitedTextReader.tsv(),
            new DocxReader(),
            new XlsxReader(),
            new PptxReader(),
            new OdtReader(),
            new OdsReader(),
            new OdpReader(),
            new RtfReader(),
            new HtmlReader(),
            new EpubReader()));
  }

  /** What a file a reader cannot finish reading is reported as. */
  public static final String UNREADABLE_MESSAGE = "the file could not be read";

  /**
   * Reads {@code input} with {@code reader}. Running out of memory while reading fails this file as
   * unreadable rather than escaping. By the time the error is caught, the read has unwound and what
   * it built is unreachable, so the heap can recover; the error itself is not kept. This is a
   * backstop, not a guarantee: the limits are what keep a hostile file small, and another thread
   * allocating at the same moment can be the one that runs out.
   *
   * @throws UnreadableDocumentException when the file can't be read, or reading it ran out of memory
   */
  public static ReadDocument read(DocumentReader reader, ReadInput input) {
    try {
      return reader.read(input);
    } catch (OutOfMemoryError e) {
      throw new UnreadableDocumentException(UNREADABLE_MESSAGE);
    }
  }

  public List<DocumentFormat> formats() {
    return readers.stream().map(DocumentReader::format).toList();
  }

  public DocumentReader byId(String formatId) {
    return readers.stream()
        .filter(r -> r.format().id().equals(formatId))
        .findFirst()
        .orElseThrow(() -> new UnsupportedFormatException("unknown document format: " + formatId));
  }

  /** A dropped file: the extension proposes readers and the bytes must agree; else signatures. */
  public DocumentReader forFile(String fileName, byte[] bytes) {
    return choose(Probe.of(bytes, fileName, ReadLimits.standard()));
  }

  /**
   * A link: a media type some reader claims proposes it; any other type (octet-stream, none, unknown) falls back to
   * the URL path's extension, then to signatures.
   */
  public DocumentReader forLink(String contentType, String url, byte[] bytes) {
    String mediaType = mediaTypeOf(contentType);
    String pathName = pathNameOf(url);
    Probe probe = Probe.of(bytes, pathName, ReadLimits.standard());
    boolean claimed =
        !mediaType.isEmpty()
            && readers.stream().anyMatch(r -> r.format().mediaTypes().contains(mediaType));
    if (claimed) {
      for (DocumentReader reader : readers) {
        if (reader.format().mediaTypes().contains(mediaType) && reader.recognizes(probe)) {
          return reader;
        }
      }
      throw unsupported(probe);
    }
    return choose(probe);
  }

  /** Pasted text is always Markdown. */
  public DocumentReader forPastedText() {
    return byId("md");
  }

  private DocumentReader choose(Probe probe) {
    String ext = probe.extension();
    boolean proposed = false;
    if (!ext.isEmpty()) {
      for (DocumentReader reader : readers) {
        if (reader.format().extensions().contains(ext)) {
          proposed = true;
          if (reader.recognizes(probe)) {
            return reader;
          }
        }
      }
    }
    if (!proposed) {
      for (DocumentReader reader : readers) {
        if (reader.signatureOnly() && reader.recognizes(probe)) {
          return reader;
        }
      }
    }
    throw unsupported(probe);
  }

  private UnsupportedFormatException unsupported(Probe probe) {
    if (probe.startsWith(OLE)) {
      return new UnsupportedFormatException(LEGACY_OFFICE_MESSAGE);
    }
    String supported =
        readers.stream()
            .flatMap(r -> r.format().extensions().stream())
            .distinct()
            .reduce((a, b) -> a + ", " + b)
            .orElse("none");
    return new UnsupportedFormatException(
        "this file type isn't supported; supported: " + supported);
  }

  private static String mediaTypeOf(String contentType) {
    if (contentType == null) {
      return "";
    }
    int semi = contentType.indexOf(';');
    String base = semi < 0 ? contentType : contentType.substring(0, semi);
    return base.trim().toLowerCase(Locale.ROOT);
  }

  private static String pathNameOf(String url) {
    if (url == null || url.isBlank()) {
      return null;
    }
    try {
      return URI.create(url.trim()).getPath();
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
