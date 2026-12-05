package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * What the OpenDocument readers share: the {@code mimetype} check, {@code content.xml}, and the
 * title and date from {@code meta.xml}.
 */
public final class OdfPackage {

  public static final String TEXT = "urn:oasis:names:tc:opendocument:xmlns:text:1.0";
  public static final String TABLE = "urn:oasis:names:tc:opendocument:xmlns:table:1.0";
  public static final String OFFICE = "urn:oasis:names:tc:opendocument:xmlns:office:1.0";
  public static final String DRAW = "urn:oasis:names:tc:opendocument:xmlns:drawing:1.0";
  public static final String STYLE = "urn:oasis:names:tc:opendocument:xmlns:style:1.0";
  public static final String PRESENTATION =
      "urn:oasis:names:tc:opendocument:xmlns:presentation:1.0";

  private static final String MIMETYPE = "mimetype";
  private static final String CONTENT = "content.xml";
  private static final String META = "meta.xml";
  private static final String DC = "http://purl.org/dc/elements/1.1/";

  private final SafeZip zip;
  private final byte[] content;

  private OdfPackage(SafeZip zip, byte[] content) {
    this.zip = zip;
    this.content = content;
  }

  /**
   * Is the first zip entry {@code mimetype}, holding exactly {@code mimetype}? Must not throw.
   */
  public static boolean isOdf(Probe probe, String mimetype) {
    return probe.isZip()
        && !probe.zipEntries().isEmpty()
        && MIMETYPE.equals(probe.zipEntries().get(0))
        && mimetype.equals(probe.zipEntryText(MIMETYPE));
  }

  /** @throws UnreadableDocumentException when the package has no {@code content.xml} */
  public static OdfPackage open(SafeZip zip) {
    byte[] content = zip.bytes(CONTENT);
    if (content == null) {
      throw new UnreadableDocumentException("the file could not be read");
    }
    return new OdfPackage(zip, content);
  }

  public byte[] content() {
    return content;
  }

  /** {@code dc:title} from {@code meta.xml}; null if absent or blank. */
  public String title() {
    String title = metaValue("title");
    return title == null || title.isBlank() ? null : title.strip();
  }

  /** {@code dc:date} from {@code meta.xml}, a date without an offset read as UTC; null if none. */
  public Instant date() {
    String value = metaValue("date");
    if (value == null) {
      return null;
    }
    try {
      TemporalAccessor parsed =
          DateTimeFormatter.ISO_DATE_TIME.parseBest(
              value.strip(), OffsetDateTime::from, LocalDateTime::from);
      return parsed instanceof OffsetDateTime offset
          ? offset.toInstant()
          : ((LocalDateTime) parsed).toInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException notDateTime) {
      try {
        return LocalDate.parse(value.strip()).atStartOfDay().toInstant(ZoneOffset.UTC);
      } catch (DateTimeParseException notDate) {
        return null;
      }
    }
  }

  private String metaValue(String localName) {
    byte[] xml = zip.bytes(META);
    if (xml == null) {
      return null;
    }
    try {
      XMLStreamReader r = SafeXml.open(xml);
      while (r.hasNext()) {
        if (r.next() == XMLStreamConstants.START_ELEMENT
            && localName.equals(r.getLocalName())
            && DC.equals(r.getNamespaceURI())) {
          return r.getElementText();
        }
      }
    } catch (XMLStreamException | UnreadableDocumentException broken) {
      return null;
    }
    return null;
  }
}
