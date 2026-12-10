package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.sun.management.ThreadMXBean;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary;
import org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification;
import org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
        new ReadLimits(10_000, 100L << 20, 200L << 20, 1_000, 2_000_000L, 200, 50, 50, 32_000_000L, 25L << 20, 500_000, 500_000, 32L << 20);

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
    ReadLimits tiny = new ReadLimits(10_000, 100L << 20, 20L, 1_000, 2_000_000L, 7_000, 50, 50, 32_000_000L, 25L << 20, 500_000, 500_000, 32L << 20);

    assertThatThrownBy(() -> read(pdf(null, "Alpha page and more words than twenty chars"), tiny))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }

  /**
   * {@code pages} pages that all draw one shared, Flate-compressed content stream of
   * {@code glyphsPerPage} glyphs, so the file stays a few kilobytes however much it draws.
   */
  private static byte[] denseText(int pages, int glyphsPerPage) throws IOException {
    StringBuilder content = new StringBuilder("BT /F1 12 Tf 72 720 Td\n");
    String line = "(" + "A".repeat(100) + ") Tj\n";
    for (int drawn = 0; drawn < glyphsPerPage; drawn += 100) {
      content.append(line);
    }
    content.append("ET\n");
    try (PDDocument doc = new PDDocument()) {
      PDStream stream =
          new PDStream(
              doc,
              new ByteArrayInputStream(content.toString().getBytes(StandardCharsets.ISO_8859_1)),
              COSName.FLATE_DECODE);
      PDResources resources = new PDResources();
      resources.put(COSName.getPDFName("F1"), new PDType1Font(Standard14Fonts.FontName.HELVETICA));
      for (int i = 0; i < pages; i++) {
        PDPage page = new PDPage();
        page.setResources(resources);
        page.setContents(stream);
        doc.addPage(page);
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      doc.save(out);
      return out.toByteArray();
    }
  }

  @Test
  void aPageDrawingMoreGlyphsThanTheLimitIsRefusedQuickly() throws IOException {
    byte[] bomb = denseText(1, 700_000);

    long started = System.nanoTime();
    assertThat(bomb.length).isLessThan(20_000);
    assertThatThrownBy(() -> read(bomb))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
  }

  @Test
  void pagesThatTogetherExpandFarBeyondTheFileSizeAreRefused() throws IOException {
    byte[] bomb = denseText(40, 100_000);
    ReadLimits limits = ReadLimits.standard().withExpansion(50, 0);

    assertThat(bomb.length * 50L).isLessThan(4_000_000L);
    assertThatThrownBy(() -> read(bomb, limits))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage(EXPANDS);
  }

  /**
   * Tika parses attachments with an AutoDetectParser it builds itself when the context names none,
   * which loads Tika's configuration through ServiceLoader and fails in the native image. The reader
   * names its own extractor, so an attachment is never parsed and its text never appears.
   */
  @Test
  void anAttachedFileIsNotParsed() throws IOException {
    byte[] attachment = pdf(null, "Attachment secret words");
    byte[] bytes;
    try (PDDocument doc = document(null, "Host page")) {
      PDEmbeddedFile embedded = new PDEmbeddedFile(doc, new ByteArrayInputStream(attachment));
      embedded.setSubtype("application/pdf");
      embedded.setSize(attachment.length);
      PDComplexFileSpecification file = new PDComplexFileSpecification();
      file.setFile("inner.pdf");
      file.setFileUnicode("inner.pdf");
      file.setEmbeddedFile(embedded);
      file.setEmbeddedFileUnicode(embedded);
      PDEmbeddedFilesNameTreeNode tree = new PDEmbeddedFilesNameTreeNode();
      tree.setNames(Map.of("inner.pdf", file));
      PDDocumentNameDictionary names = new PDDocumentNameDictionary(doc.getDocumentCatalog());
      names.setEmbeddedFiles(tree);
      doc.getDocumentCatalog().setNames(names);
      bytes = save(doc);
    }

    ReadDocument doc = read(bytes);

    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("page 1");
    assertThat(doc.parts()).allSatisfy(part -> assertThat(part.text()).doesNotContain("Attachment secret"));
  }

  /**
   * A content stream that decodes to {@code decodedBytes} with one huge token or operand list of
   * {@code kind}, Flate-compressed as it is written so the test never holds it decoded.
   */
  private static byte[] flood(String kind, long decodedBytes) throws IOException {
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (DeflaterOutputStream out = new DeflaterOutputStream(compressed, new Deflater(9))) {
      String open = switch (kind) {
        case "lit" -> "(";
        case "hex" -> "<";
        case "arr" -> "[";
        default -> "";
      };
      String close = switch (kind) {
        case "lit" -> ") Tj";
        case "hex" -> "> Tj";
        case "arr" -> "] TJ";
        case "ops" -> " Tj";
        default -> "";
      };
      byte[] unit = switch (kind) {
        case "lit" -> "A".getBytes(StandardCharsets.ISO_8859_1);
        case "hex" -> "4".getBytes(StandardCharsets.ISO_8859_1);
        case "ops", "arr" -> "0 ".getBytes(StandardCharsets.ISO_8859_1);
        default -> " ".getBytes(StandardCharsets.ISO_8859_1);
      };
      byte[] chunk = new byte[1 << 16];
      for (int i = 0; i < chunk.length; i++) {
        chunk[i] = unit[i % unit.length];
      }
      out.write(("BT /F1 12 Tf 72 720 Td " + open).getBytes(StandardCharsets.ISO_8859_1));
      for (long written = 0; written < decodedBytes; written += chunk.length) {
        out.write(chunk);
      }
      out.write((close + " ET\n").getBytes(StandardCharsets.ISO_8859_1));
    }
    return compressed.toByteArray();
  }

  private static byte[] flate(String content) throws IOException {
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (DeflaterOutputStream out = new DeflaterOutputStream(compressed)) {
      out.write(content.getBytes(StandardCharsets.ISO_8859_1));
    }
    return compressed.toByteArray();
  }

  /**
   * A PDF written by hand: {@code pages} pages that each draw the compressed {@code content}, with
   * Helvetica as {@code /F1}; when {@code form} is not null every page can also draw it as the
   * Form XObject {@code /X0}, whose own resources name {@code /F1} and, when {@code formDrawsItself},
   * {@code /X0} again.
   */
  private static byte[] handWritten(int pages, byte[] content, byte[] form, boolean formDrawsItself)
      throws IOException {
    ByteArrayOutputStream pdf = new ByteArrayOutputStream();
    List<Integer> offsets = new ArrayList<>();
    int firstPage = 6;
    String resources = "<</Font<</F1 5 0 R>>" + (form != null ? "/XObject<</X0 4 0 R>>" : "") + ">>";
    StringBuilder kids = new StringBuilder();
    for (int i = 0; i < pages; i++) {
      kids.append(firstPage + i).append(" 0 R ");
    }
    write(pdf, "%PDF-1.4\n");
    offsets.add(pdf.size());
    write(pdf, "1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n");
    offsets.add(pdf.size());
    write(pdf, "2 0 obj<</Type/Pages/Kids[" + kids + "]/Count " + pages + ">>endobj\n");
    offsets.add(pdf.size());
    write(pdf, "3 0 obj<</Length " + content.length + "/Filter/FlateDecode>>stream\n");
    pdf.write(content);
    write(pdf, "\nendstream endobj\n");
    offsets.add(pdf.size());
    byte[] formBytes = form == null ? new byte[0] : form;
    write(pdf, "4 0 obj<</Type/XObject/Subtype/Form/BBox[0 0 612 792]/Resources<</Font<</F1 5 0 R>>"
        + (formDrawsItself ? "/XObject<</X0 4 0 R>>" : "") + ">>/Length " + formBytes.length
        + "/Filter/FlateDecode>>stream\n");
    pdf.write(formBytes);
    write(pdf, "\nendstream endobj\n");
    offsets.add(pdf.size());
    write(pdf, "5 0 obj<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>endobj\n");
    for (int i = 0; i < pages; i++) {
      offsets.add(pdf.size());
      write(pdf, (firstPage + i) + " 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 612 792]/Contents 3 0 R/Resources "
          + resources + ">>endobj\n");
    }
    int xref = pdf.size();
    write(pdf, "xref\n0 " + (offsets.size() + 1) + "\n0000000000 65535 f \n");
    for (int offset : offsets) {
      write(pdf, String.format("%010d 00000 n \n", offset));
    }
    write(pdf, "trailer<</Size " + (offsets.size() + 1) + "/Root 1 0 R>>\nstartxref\n" + xref + "\n%%EOF\n");
    return pdf.toByteArray();
  }

  private static void write(ByteArrayOutputStream out, String text) {
    out.writeBytes(text.getBytes(StandardCharsets.ISO_8859_1));
  }

  /** Bytes the current thread allocates while {@code read} runs; it must end in a refusal. */
  private static long allocatedWhileRefusing(Runnable read, String message) {
    ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    long before = threads.getCurrentThreadAllocatedBytes();
    assertThatThrownBy(read::run).isInstanceOf(UnreadableDocumentException.class).hasMessage(message);
    return threads.getCurrentThreadAllocatedBytes() - before;
  }

  /**
   * One page whose single content stream decodes to 40 MB of one token or operand list: a literal
   * string, a hex string, a run of operands, or an array. PDFBox would decode it whole and parse the
   * token before any glyph is counted, so it is refused by its decoded size first, allocating a
   * small fraction of it. The glyph limit is lifted so only the content limit can refuse.
   */
  @ParameterizedTest
  @ValueSource(strings = {"lit", "hex", "ops", "arr"})
  void aPageWhoseContentDecodesBeyondTheLimitIsRefusedBeforeItIsParsed(String kind) throws IOException {
    byte[] bomb = handWritten(1, flood(kind, 40L << 20), null, false);
    ReadLimits limits = ReadLimits.standard().withPdfPages(Integer.MAX_VALUE, 32L << 20);

    long started = System.nanoTime();
    long allocated =
        allocatedWhileRefusing(() -> read(bomb, limits), "the file is too large to read safely");

    assertThat(bomb.length).isLessThan(200_000);
    assertThat(allocated).as("bytes allocated").isLessThan(24L << 20);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
  }

  @Test
  void aFormXObjectWhoseContentDecodesBeyondTheLimitIsRefusedBeforeItIsParsed() throws IOException {
    byte[] bomb = handWritten(1, flate("/X0 Do\n"), flood("ops", 40L << 20), false);

    long allocated =
        allocatedWhileRefusing(() -> read(bomb), "the file is too large to read safely");

    assertThat(allocated).as("bytes allocated").isLessThan(24L << 20);
  }

  @Test
  void aFormThatDrawsItselfIsMeasuredOnceAndRead() throws IOException {
    byte[] pdf = handWritten(1, flate("BT /F1 12 Tf 72 720 Td (Cover) Tj ET /X0 Do\n"),
        flate("/X0 Do BT /F1 12 Tf 72 700 Td (Inside) Tj ET\n"), true);

    ReadDocument doc = assertTimeoutPreemptively(
        Duration.ofSeconds(10), () -> read(pdf));

    assertThat(doc.parts()).extracting(ReadPart::text).anyMatch(text -> text.contains("Cover"));
  }

  @Test
  void pagesSharingOneLargeStreamAreChargedPerPageAgainstTheDocumentTotal() throws IOException {
    byte[] pdf = handWritten(6, flood("space", 1L << 20), null, false);
    ReadLimits limits = new ReadLimits(10_000, 100L << 20, 5L << 20, 1_000, 2_000_000L, 7_000, 50, 50,
        32_000_000L, 25L << 20, 500_000, 500_000, 32L << 20);

    assertThatThrownBy(() -> read(pdf, limits))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }

  @Test
  void aPageWhoseContentIsCompressedAsAnImageIsRefused() throws IOException {
    byte[] pdf = handWritten(1, flate("BT /F1 12 Tf 72 720 Td (Hidden) Tj ET\n"), null, false);
    String text = new String(pdf, StandardCharsets.ISO_8859_1)
        .replaceFirst("/Filter/FlateDecode>>stream", "/Filter/DCTDecode  >>stream");
    byte[] image = text.getBytes(StandardCharsets.ISO_8859_1);

    assertThat(image).hasSameSizeAs(pdf);
    assertThatThrownBy(() -> read(image))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file could not be read");
  }

  /** Text outside the pages (bookmarks) is charged too, and its refusal keeps the budget's own reason. */
  @Test
  void bookmarksThatExpandBeyondTheGuardAreRefusedAsAnExpansion() throws IOException {
    byte[] bytes;
    try (PDDocument doc = document(null, "Alpha page")) {
      PDDocumentOutline outline = new PDDocumentOutline();
      doc.getDocumentCatalog().setDocumentOutline(outline);
      for (int i = 0; i < 400; i++) {
        PDOutlineItem item = new PDOutlineItem();
        item.setTitle("b".repeat(5_000));
        outline.addLast(item);
      }
      bytes = save(doc);
    }
    ReadLimits limits = ReadLimits.standard().withExpansion(50, 0);

    assertThat(bytes.length * 50L).isLessThan(2_000_000L);
    assertThatThrownBy(() -> read(bytes, limits))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage(EXPANDS);
  }

  // ---- round 2: every stream PDFBox decodes, form depth, form draws ----

  /** {@code unit} repeated to {@code decodedBytes}, between {@code prefix} and {@code suffix}, Flate-compressed as it is written. */
  private static byte[] deflated(String prefix, String unit, long decodedBytes, String suffix) throws IOException {
    ByteArrayOutputStream compressed = new ByteArrayOutputStream();
    try (DeflaterOutputStream out = new DeflaterOutputStream(compressed, new Deflater(9))) {
      byte[] units = unit.getBytes(StandardCharsets.ISO_8859_1);
      byte[] chunk = new byte[1 << 16];
      for (int i = 0; i < chunk.length; i++) {
        chunk[i] = units[i % units.length];
      }
      out.write(prefix.getBytes(StandardCharsets.ISO_8859_1));
      for (long written = 0; written < decodedBytes; written += chunk.length) {
        out.write(chunk);
      }
      out.write(suffix.getBytes(StandardCharsets.ISO_8859_1));
    }
    return compressed.toByteArray();
  }

  /** A stream object's body: {@code <<dictionary /Length n>>stream ... endstream}. */
  private static byte[] stream(String dictionary, byte[] data) {
    return stream(dictionary, data, ">>stream\n");
  }

  /** As {@link #stream(String, byte[])}, with {@code close} written between the dictionary and the data. */
  private static byte[] stream(String dictionary, byte[] data, String close) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    write(out, "<<" + dictionary + "/Length " + data.length + close);
    out.writeBytes(data);
    write(out, "\nendstream\n");
    return out.toByteArray();
  }

  private static byte[] object(String body) {
    return body.getBytes(StandardCharsets.ISO_8859_1);
  }

  /** A PDF of the given numbered object bodies with a classic cross-reference table; object 1 is the catalog. */
  private static byte[] assemble(Map<Integer, byte[]> objects) {
    java.util.TreeMap<Integer, byte[]> sorted = new java.util.TreeMap<>(objects);
    ByteArrayOutputStream pdf = new ByteArrayOutputStream();
    write(pdf, "%PDF-1.4\n");
    int max = sorted.lastKey();
    long[] offsets = new long[max + 1];
    for (Map.Entry<Integer, byte[]> entry : sorted.entrySet()) {
      offsets[entry.getKey()] = pdf.size();
      write(pdf, entry.getKey() + " 0 obj");
      pdf.writeBytes(entry.getValue());
      write(pdf, "endobj\n");
    }
    int xref = pdf.size();
    StringBuilder table = new StringBuilder("xref\n0 " + (max + 1) + "\n0000000000 65535 f \n");
    for (int i = 1; i <= max; i++) {
      table.append(offsets[i] == 0 ? "0000000000 65535 f \n" : String.format("%010d 00000 n \n", offsets[i]));
    }
    table.append("trailer<</Size ").append(max + 1).append("/Root 1 0 R>>\nstartxref\n").append(xref).append("\n%%EOF\n");
    write(pdf, table.toString());
    return pdf.toByteArray();
  }

  /** One page drawing {@code content} with Helvetica, or {@code font}, as {@code /F1}; object 5 is the font, 6 and up are free. */
  private static Map<Integer, byte[]> onePage(String content, String font, String xobjects, String catalogExtra) {
    Map<Integer, byte[]> objects = new java.util.HashMap<>();
    objects.put(1, object("<</Type/Catalog/Pages 2 0 R" + catalogExtra + ">>"));
    objects.put(2, object("<</Type/Pages/Kids[3 0 R]/Count 1>>"));
    objects.put(3, object("<</Type/Page/Parent 2 0 R/MediaBox[0 0 612 792]/Contents 4 0 R/Resources<</Font<</F1 5 0 R>>"
        + (xobjects.isEmpty() ? "" : "/XObject<<" + xobjects + ">>") + ">>>>"));
    objects.put(4, stream("", content.getBytes(StandardCharsets.ISO_8859_1)));
    objects.put(5, object(font == null ? "<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>" : font));
    return objects;
  }

  private static final String SHOW_A = "BT /F1 12 Tf 72 720 Td (Alpha) Tj ET\n";
  private static final String TOO_LARGE = "the file is too large to read safely";

  private void assertRefusedQuickly(byte[] pdf) {
    long started = System.nanoTime();
    long allocated = allocatedWhileRefusing(() -> read(pdf), TOO_LARGE);
    assertThat(allocated).as("bytes allocated").isLessThan(48L << 20);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
  }

  /**
   * A form first reached at the end of a 49-form chain is also drawn by the page directly, and the
   * form it draws holds 40 MB of one string: every reachable form is measured, however deep.
   */
  @Test
  void aFormReachedFirstDeepInAChainIsMeasuredWithEverythingItDraws() throws IOException {
    Map<Integer, byte[]> objects = onePage("/X Do\n", null, "/A 10 0 R/X 6 0 R", "");
    objects.put(6, stream("/Type/XObject/Subtype/Form/BBox[0 0 10 10]/Resources<</XObject<</Y 7 0 R>>>>", object("/Y Do\n")));
    objects.put(7, stream("/Type/XObject/Subtype/Form/BBox[0 0 10 10]/Resources<</Font<</F1 5 0 R>>>>/Filter/FlateDecode",
        deflated("BT /F1 12 Tf (", "A", 40L << 20, ") Tj ET\n")));
    for (int k = 1; k <= 49; k++) {
      String next = k < 49 ? "/N " + (10 + k) + " 0 R" : "/X 6 0 R";
      objects.put(9 + k, stream("/Type/XObject/Subtype/Form/BBox[0 0 10 10]/Resources<</XObject<<" + next + ">>>>", new byte[0]));
    }

    assertRefusedQuickly(assemble(objects));
  }

  /** PDFBox decodes a ToUnicode CMap, an embedded font and XMP metadata whole; each 40 MB one is refused first. */
  @ParameterizedTest
  @ValueSource(strings = {"cmap", "font", "xmp"})
  void aSideStreamThatDecodesBeyondTheLimitIsRefusedBeforeItIsRead(String kind) throws IOException {
    String font = switch (kind) {
      case "cmap" -> "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/ToUnicode 6 0 R>>";
      case "font" -> "<</Type/Font/Subtype/TrueType/BaseFont/X/FirstChar 65/LastChar 65/Widths[500]"
          + "/FontDescriptor<</Type/FontDescriptor/FontName/X/Flags 32/FontBBox[0 0 1 1]/ItalicAngle 0"
          + "/Ascent 1/Descent 0/CapHeight 1/StemV 1/FontFile2 6 0 R>>>>";
      default -> null;
    };
    Map<Integer, byte[]> objects = onePage(SHOW_A, font, "", kind.equals("xmp") ? "/Metadata 6 0 R" : "");
    objects.put(6, stream((kind.equals("xmp") ? "/Type/Metadata/Subtype/XML" : "") + "/Filter/FlateDecode",
        deflated("", kind.equals("font") ? "\0" : " ", 40L << 20, "")));

    assertRefusedQuickly(assemble(objects));
  }

  /** The catalog sits in an object stream PDFBox decodes while it loads the file. */
  @ParameterizedTest
  @ValueSource(longs = {40L << 20, 10L << 20})
  void anObjectStreamThatDecodesBeyondItsLimitIsRefusedBeforeTheFileIsLoaded(long decoded) throws IOException {
    assertRefusedQuickly(catalogInObjectStream(decoded, "", ">>stream\n"));
  }

  /**
   * The catalog in a Flate object stream padded to {@code decoded} bytes, with {@code extra} in its
   * dictionary and {@code close} between the dictionary and the data; a cross-reference stream finds it.
   */
  private static byte[] catalogInObjectStream(long decoded, String extra, String close) throws IOException {
    String header = "1 0 ";
    byte[] objstm = deflated(header + "<</Type/Catalog/Pages 2 0 R>>", " ", decoded, "");
    ByteArrayOutputStream pdf = new ByteArrayOutputStream();
    write(pdf, "%PDF-1.5\n");
    int o2 = pdf.size();
    write(pdf, "2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n");
    int o3 = pdf.size();
    write(pdf, "3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 612 792]>>endobj\n");
    int o4 = pdf.size();
    write(pdf, "4 0 obj<</Type/ObjStm/N 1/First " + header.length() + extra + "/Filter/FlateDecode/Length " + objstm.length + close);
    pdf.writeBytes(objstm);
    write(pdf, "\nendstream endobj\n");
    int o5 = pdf.size();
    java.nio.ByteBuffer xref = java.nio.ByteBuffer.allocate(6 * 7);
    xref.put((byte) 0).putInt(0).putShort((short) -1);
    xref.put((byte) 2).putInt(4).putShort((short) 0);
    for (int offset : new int[] {o2, o3, o4, o5}) {
      xref.put((byte) 1).putInt(offset).putShort((short) 0);
    }
    write(pdf, "5 0 obj<</Type/XRef/Size 6/W[1 4 2]/Root 1 0 R/Length " + xref.capacity() + ">>stream\n");
    pdf.writeBytes(xref.array());
    write(pdf, "\nendstream endobj\nstartxref\n" + o5 + "\n%%EOF\n");
    return pdf.toByteArray();
  }

  /** XMP parsing slows sharply with size; metadata over its limit is left out and the text still read. */
  @Test
  void largeXmpMetadataIsLeftOutAndTheTextStillRead() throws IOException {
    StringBuilder xmp = new StringBuilder("<?xpacket begin=\"\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?><x:xmpmeta xmlns:x=\"adobe:ns:meta/\">"
        + "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"><rdf:Description rdf:about=\"\" "
        + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:subject><rdf:Bag>");
    for (int i = 0; xmp.length() < 2 << 20; i++) {
      xmp.append("<rdf:li>k").append(i).append("</rdf:li>");
    }
    xmp.append("</rdf:Bag></dc:subject></rdf:Description></rdf:RDF></x:xmpmeta><?xpacket end=\"w\"?>");
    Map<Integer, byte[]> objects = onePage(SHOW_A, null, "", "/Metadata 6 0 R");
    objects.put(6, stream("/Type/Metadata/Subtype/XML", object(xmp.toString())));
    byte[] pdf = assemble(objects);

    ReadDocument doc = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> read(pdf));

    assertThat(doc.parts()).extracting(ReadPart::text).containsExactly("Alpha");
  }

  /** Forms that each draw the next ten times: a few kilobytes that would take PDFBox hours to draw. */
  private static byte[] fan(int depth) {
    Map<Integer, byte[]> objects = onePage("/N Do\n", null, "/N 10 0 R", "");
    for (int k = 1; k <= depth; k++) {
      String resources = k < depth ? "/Resources<</XObject<</N " + (10 + k) + " 0 R>>>>" : "";
      objects.put(9 + k, stream("/Type/XObject/Subtype/Form/BBox[0 0 10 10]" + resources,
          object(k < depth ? "/N Do ".repeat(10) : "0 0 m")));
    }
    return assemble(objects);
  }

  @Test
  void aPageDrawingFormsMoreTimesThanTheLimitIsRefusedQuickly() {
    byte[] pdf = fan(50);

    assertThat(pdf.length).isLessThan(20_000);
    assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThatThrownBy(() -> read(pdf))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage(TOO_LARGE));
  }

  @Test
  void anInterruptedReadStopsAndKeepsTheInterrupt() {
    byte[] pdf = fan(6);
    try {
      Thread.currentThread().interrupt();
      assertThatThrownBy(() -> read(pdf)).isInstanceOf(UnreadableDocumentException.class)
          .hasMessage("reading the file was stopped");
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  /** An owner-password PDF is read, so its streams are measured once PDFBox has decrypted them. */
  @Test
  void anEncryptedFilesSideStreamIsMeasuredOnceDecrypted() throws IOException {
    byte[] bytes;
    try (PDDocument doc = document(null, "Alpha page")) {
      org.apache.pdfbox.cos.COSStream cmap = doc.getDocument().createCOSStream();
      try (java.io.OutputStream raw = cmap.createRawOutputStream()) {
        raw.write(deflated("", " ", 40L << 20, ""));
      }
      cmap.setItem(COSName.FILTER, COSName.FLATE_DECODE);
      PDPage page = doc.getPage(0);
      for (COSName name : page.getResources().getFontNames()) {
        page.getResources().getFont(name).getCOSObject().setItem(COSName.TO_UNICODE, cmap);
      }
      AccessPermission permission = new AccessPermission();
      StandardProtectionPolicy policy = new StandardProtectionPolicy("owner", "", permission);
      doc.protect(policy);
      bytes = save(doc);
    }

    assertRefusedQuickly(bytes);
  }

  /** A real document with an embedded TrueType subset and its ToUnicode CMap still reads. */
  @Test
  void aDocumentWithAnEmbeddedFontAndToUnicodeMapIsRead() throws IOException {
    byte[] bytes;
    try (PDDocument doc = new PDDocument()) {
      PDPage page = new PDPage();
      doc.addPage(page);
      org.apache.pdfbox.pdmodel.font.PDType0Font font;
      try (InputStream ttf = PDDocument.class.getResourceAsStream("/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf")) {
        font = org.apache.pdfbox.pdmodel.font.PDType0Font.load(doc, ttf);
      }
      try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
        content.beginText();
        content.setFont(font, 12);
        content.newLineAtOffset(72, 720);
        content.showText("Embedded Ünïcödé text");
        content.endText();
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      doc.save(out, org.apache.pdfbox.pdfwriter.compress.CompressParameters.NO_COMPRESSION);
      bytes = out.toByteArray();
    }
    assertThat(new String(bytes, StandardCharsets.ISO_8859_1)).contains("/ToUnicode").contains("/FontFile2");

    assertThat(read(bytes).parts()).extracting(ReadPart::text).containsExactly("Embedded Ünïcödé text");
  }

  // ---- round 3: scan bypasses ----

  private static final String CMAP_FONT = "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/ToUnicode 6 0 R>>";
  private static final String TRUETYPE_FONT = "<</Type/Font/Subtype/TrueType/BaseFont/X/FirstChar 65/LastChar 65/Widths[500]"
      + "/FontDescriptor<</Type/FontDescriptor/FontName/X/Flags 32/FontBBox[0 0 1 1]/ItalicAngle 0"
      + "/Ascent 1/Descent 0/CapHeight 1/StemV 1/FontFile2 6 0 R>>>>";

  /** One page whose font reads object 6, written with {@code dictionary} and {@code close}. */
  private static byte[] sideStream(String font, String dictionary, String close) throws IOException {
    Map<Integer, byte[]> objects = onePage(SHOW_A, font, "", "");
    objects.put(6, stream(dictionary, deflated("", font.equals(TRUETYPE_FONT) ? "\0" : " ", 40L << 20, ""), close));
    return assemble(objects);
  }

  /** PDFBox reads a CMap or a font program whatever {@code /Subtype} the stream claims. */
  @ParameterizedTest
  @ValueSource(strings = {"cmap", "font"})
  void aSideStreamClaimingToBeAnImageIsStillMeasured(String kind) throws IOException {
    String font = kind.equals("cmap") ? CMAP_FONT : TRUETYPE_FONT;

    assertRefusedQuickly(sideStream(font, "/Subtype/Image/Filter/FlateDecode", ">>stream\n"));
  }

  @Test
  void anObjectStreamClaimingToBeAnImageIsStillMeasured() throws IOException {
    assertRefusedQuickly(catalogInObjectStream(40L << 20, "/Subtype/Image", ">>stream\n"));
  }

  /** The filters before an image codec still run in full, so what they produce is measured. */
  @Test
  void theFiltersBeforeAnImageCodecAreMeasured() throws IOException {
    assertRefusedQuickly(sideStream(CMAP_FONT, "/Filter[/FlateDecode/DCTDecode]", ">>stream\n"));
  }

  /** PDFBox skips a comment between the dictionary and {@code stream}. */
  @Test
  void aCommentBeforeTheStreamKeywordDoesNotHideTheStream() throws IOException {
    assertRefusedQuickly(sideStream(CMAP_FONT, "/Filter/FlateDecode", ">>%x\nstream\n"));
    assertRefusedQuickly(catalogInObjectStream(40L << 20, "", ">> % comment\r\n%another\nstream\n"));
  }

  /** A {@code /Filter} stored in an object stream can't be resolved from the bytes, so the stream is refused. */
  @Test
  void aStreamWhoseFilterIsStoredInAnObjectStreamIsRefused() throws IOException {
    byte[] big = deflated("", " ", 40L << 20, "");
    String catalog = "<</Type/Catalog/Pages 2 0 R>>";
    String header = "1 0 9 " + (catalog.length() + 1) + " ";
    String packed = header + catalog + " /FlateDecode";
    ByteArrayOutputStream pdf = new ByteArrayOutputStream();
    write(pdf, "%PDF-1.5\n");
    int[] offsets = new int[10];
    offsets[2] = pdf.size();
    write(pdf, "2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n");
    offsets[3] = pdf.size();
    write(pdf, "3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 612 792]/Contents 4 0 R/Resources<</Font<</F1 5 0 R>>>>>>endobj\n");
    offsets[4] = pdf.size();
    write(pdf, "4 0 obj");
    pdf.writeBytes(stream("", object(SHOW_A)));
    write(pdf, "endobj\n");
    offsets[5] = pdf.size();
    write(pdf, "5 0 obj" + CMAP_FONT + "endobj\n");
    offsets[6] = pdf.size();
    write(pdf, "6 0 obj<</Filter 9 0 R/Length " + big.length + ">>stream\n");
    pdf.writeBytes(big);
    write(pdf, "\nendstream endobj\n");
    offsets[7] = pdf.size();
    write(pdf, "7 0 obj<</Type/ObjStm/N 2/First " + header.length() + "/Length " + packed.length() + ">>stream\n" + packed + "\nendstream endobj\n");
    int o8 = pdf.size();
    java.nio.ByteBuffer xref = java.nio.ByteBuffer.allocate(10 * 7);
    int[][] rows = {{0, 0, 65535}, {2, 7, 0}, {1, offsets[2], 0}, {1, offsets[3], 0}, {1, offsets[4], 0}, {1, offsets[5], 0},
        {1, offsets[6], 0}, {1, offsets[7], 0}, {1, o8, 0}, {2, 7, 1}};
    for (int[] row : rows) {
      xref.put((byte) row[0]).putInt(row[1]).putShort((short) row[2]);
    }
    write(pdf, "8 0 obj<</Type/XRef/Size 10/W[1 4 2]/Root 1 0 R/Length " + xref.capacity() + ">>stream\n");
    pdf.writeBytes(xref.array());
    write(pdf, "\nendstream endobj\nstartxref\n" + o8 + "\n%%EOF\n");

    assertThatThrownBy(() -> read(pdf.toByteArray()))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file could not be read");
  }

  /**
   * After loading, every font's ToUnicode map and font program is measured whatever it claims to be.
   * In an encrypted file the byte scan sees only ciphertext, so this is the check that catches it.
   */
  @ParameterizedTest
  @ValueSource(strings = {"ToUnicode", "FontFile2"})
  void anEncryptedFilesFontStreamsAreMeasuredWhateverTheyClaimToBe(String key) throws IOException {
    byte[] bytes;
    try (PDDocument doc = document(null, "Alpha page")) {
      org.apache.pdfbox.cos.COSStream side = doc.getDocument().createCOSStream();
      try (java.io.OutputStream raw = side.createRawOutputStream()) {
        raw.write(deflated("", " ", 40L << 20, ""));
      }
      side.setItem(COSName.FILTER, COSName.FLATE_DECODE);
      side.setItem(COSName.SUBTYPE, COSName.IMAGE);
      PDPage page = doc.getPage(0);
      for (COSName name : page.getResources().getFontNames()) {
        org.apache.pdfbox.cos.COSDictionary font = page.getResources().getFont(name).getCOSObject();
        if (key.equals("ToUnicode")) {
          font.setItem(COSName.TO_UNICODE, side);
        } else {
          org.apache.pdfbox.cos.COSDictionary descriptor = new org.apache.pdfbox.cos.COSDictionary();
          descriptor.setItem(COSName.TYPE, COSName.FONT_DESC);
          descriptor.setItem(COSName.FONT_FILE2, side);
          font.setItem(COSName.FONT_DESC, descriptor);
        }
      }
      doc.protect(new StandardProtectionPolicy("owner", "", new AccessPermission()));
      bytes = save(doc);
    }

    assertRefusedQuickly(bytes);
  }
}

