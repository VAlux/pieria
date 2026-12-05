package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

/** PDFs are generated in memory with PDFBox, so no binary fixture is committed. */
class PdfReaderTests extends DocumentReaderContractTests {

  /** One page per entry; a null or empty entry is a page without text. */
  private static PDDocument document(String title, String... pages) throws IOException {
    PDDocument doc = new PDDocument();
    for (String text : pages) {
      PDPage page = new PDPage();
      doc.addPage(page);
      if (text == null || text.isEmpty()) {
        continue;
      }
      try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
        content.beginText();
        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
        content.setLeading(14);
        content.newLineAtOffset(40, 750);
        for (String line : text.split("\n")) {
          content.showText(line);
          content.newLine();
        }
        content.endText();
      }
    }
    if (title != null) {
      doc.getDocumentInformation().setTitle(title);
    }
    return doc;
  }

  private static byte[] save(PDDocument doc) {
    try (doc; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      doc.save(out);
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] pdf(String title, String... pages) {
    try {
      return save(document(title, pages));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private ReadDocument read(byte[] bytes, ReadLimits limits) {
    return reader().read(new ReadInput(bytes, "a.pdf", null, limits));
  }

  private ReadDocument read(byte[] bytes) {
    return read(bytes, ReadLimits.standard());
  }

  @Override
  protected DocumentReader reader() {
    return new PdfReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(new Fixture("two-pages.pdf", pdf("Two Pages", "Alpha page", "Beta page")));
  }

  @Override
  protected List<byte[]> malformed() {
    return List.of(
        "%PDF-1.7\nthis is not a valid pdf body\n%%EOF".getBytes(StandardCharsets.ISO_8859_1),
        "%PDF-".getBytes(StandardCharsets.ISO_8859_1));
  }

  @Test
  void describesItself() {
    var format = reader().format();
    assertThat(format.id()).isEqualTo("pdf");
    assertThat(format.displayName()).isEqualTo("PDF document");
    assertThat(format.extensions()).containsExactly("pdf");
    assertThat(format.mediaTypes()).containsExactly("application/pdf");
    assertThat(format.originalMediaType()).isEqualTo("application/pdf");
    assertThat(format.inlineViewable()).isTrue();
    assertThat(reader().signatureOnly()).isTrue();
  }

  @Test
  void onePartPerPage() {
    ReadDocument doc = read(pdf("Two Pages", "Alpha page", "Beta page"));

    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("page 1", "page 2");
    assertThat(doc.parts().get(0).text()).contains("Alpha page");
    assertThat(doc.parts().get(1).text()).contains("Beta page");
    assertThat(doc.parts().get(0).locator()).isEqualTo(Map.of("page", 1));
    assertThat(doc.parts().get(1).locator()).isEqualTo(Map.of("page", 2));
  }

  @Test
  void titleFromMetadata() {
    assertThat(read(pdf("Two Pages", "Alpha")).title()).isEqualTo("Two Pages");
    assertThat(read(pdf(null, "Alpha")).title()).isNull();
  }

  @Test
  void emptyPagesDropped() {
    ReadDocument doc = read(pdf(null, "", "Beta page", ""));

    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("page 2");
    assertThat(read(pdf(null, "", "")).parts()).isEmpty();
  }

  @Test
  void dateIsTheModifiedDateElseTheCreatedDate() throws IOException {
    Calendar created = utc(2024, Calendar.MARCH, 1);
    Calendar modified = utc(2024, Calendar.APRIL, 2);
    try (PDDocument doc = document(null, "Alpha")) {
      doc.getDocumentInformation().setCreationDate(created);
      assertThat(read(save(doc)).date()).isEqualTo(created.toInstant());
    }
    try (PDDocument doc = document(null, "Alpha")) {
      doc.getDocumentInformation().setCreationDate(created);
      doc.getDocumentInformation().setModificationDate(modified);
      assertThat(read(save(doc)).date()).isEqualTo(modified.toInstant());
    }
    assertThat(read(pdf(null, "Alpha")).date()).isNull();
  }

  private static Calendar utc(int year, int month, int day) {
    Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
    c.clear();
    c.set(year, month, day, 12, 0, 0);
    return c;
  }

  @Test
  void aPageLongerThanThePartSizeIsSplitWithTheSamePageLocator() {
    String line = "word ".repeat(10).strip();
    String text = String.join("\n", java.util.Collections.nCopies(40, line));
    ReadLimits small =
        new ReadLimits(10_000, 100L << 20, 200L << 20, 1_000, 2_000_000L, 200, 50);

    ReadDocument doc = read(pdf(null, text, "Beta page"), small);

    List<ReadPart> first = doc.parts().stream().filter(p -> p.label().equals("page 1")).toList();
    assertThat(first.size()).isGreaterThan(1);
    assertThat(first).allSatisfy(p -> {
      assertThat(p.locator()).isEqualTo(Map.of("page", 1));
      assertThat(p.text().length()).isLessThanOrEqualTo(200);
    });
    assertThat(first.stream().map(p -> p.text().replaceAll("\\s+", " ")).reduce("", (a, b) -> a + " " + b)
            .split("word", -1).length - 1)
        .isEqualTo(400);
    assertThat(doc.parts().getLast().label()).isEqualTo("page 2");
  }

  @Test
  void outlineTextIsNotAttributedToTheLastPage() throws IOException {
    byte[] bytes;
    try (PDDocument doc = document(null, "Alpha page", "Beta page")) {
      PDDocumentOutline outline = new PDDocumentOutline();
      doc.getDocumentCatalog().setDocumentOutline(outline);
      PDOutlineItem item = new PDOutlineItem();
      item.setTitle("Chapter One Bookmark");
      outline.addLast(item);
      bytes = save(doc);
    }

    ReadDocument doc = read(bytes);

    assertThat(doc.parts()).extracting(ReadPart::label)
        .containsExactly("page 1", "page 2", "bookmarks and form fields");
    assertThat(doc.parts().get(1).text()).contains("Beta page").doesNotContain("Bookmark");
    assertThat(doc.parts().get(2).text()).contains("Chapter One Bookmark");
    assertThat(doc.parts().get(2).locator()).isEqualTo(Map.of("section", "outline and forms"));
  }

  @Test
  void anEncryptedPdfIsUnreadableWithAPeopleReadableMessage() throws IOException {
    byte[] encrypted;
    try (PDDocument doc = document(null, "Secret")) {
      StandardProtectionPolicy policy =
          new StandardProtectionPolicy("owner", "user", new AccessPermission());
      policy.setEncryptionKeyLength(128);
      doc.protect(policy);
      encrypted = save(doc);
    }

    assertThatThrownBy(() -> read(encrypted))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("password-protected PDFs aren't supported yet")
        .hasCauseInstanceOf(org.apache.tika.exception.EncryptedDocumentException.class);
  }

  @Test
  void extractedTextBeyondTheTotalBudgetIsRefused() {
    ReadLimits tiny = new ReadLimits(10_000, 100L << 20, 20L, 1_000, 2_000_000L, 7_000, 50);

    assertThatThrownBy(() -> read(pdf(null, "Alpha page and more words than twenty chars"), tiny))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }
}
