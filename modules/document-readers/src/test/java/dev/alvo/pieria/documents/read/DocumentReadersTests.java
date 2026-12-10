package dev.alvo.pieria.documents.read;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DocumentReadersTests {

  private static final DocumentFormat PDF =
      new DocumentFormat(
          "pdf", "PDF", List.of("pdf"), List.of("application/pdf"), "application/pdf", true);
  private static final DocumentFormat TXT =
      new DocumentFormat(
          "txt", "Text", List.of("txt"), List.of("text/plain"), "text/plain", false);

  private static final class Stub implements DocumentReader {
    private final DocumentFormat format;
    private final boolean signature;

    Stub(DocumentFormat format, boolean signature) {
      this.format = format;
      this.signature = signature;
    }

    @Override
    public DocumentFormat format() {
      return format;
    }

    @Override
    public boolean recognizes(Probe probe) {
      return signature ? probe.startsWithAscii("%PDF-") : !probe.hasBinarySignature();
    }

    @Override
    public ReadDocument read(ReadInput input) {
      return new ReadDocument(null, null, List.of(new ReadPart(Map.of(), "x", "y")));
    }

    @Override
    public boolean signatureOnly() {
      return signature;
    }
  }

  private final DocumentReaders readers =
      new DocumentReaders(List.of(new Stub(PDF, true), new Stub(TXT, false)));

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.ISO_8859_1);
  }

  @Test
  void extensionIsCaseInsensitive() {
    assertThat(readers.forFile("REPORT.PDF", ascii("%PDF-1.7 x")).format().id()).isEqualTo("pdf");
  }

  @Test
  void unknownExtensionFallsBackToSignature() {
    assertThat(readers.forFile("file", ascii("%PDF-1.7 x")).format().id()).isEqualTo("pdf");
    assertThat(readers.forFile("file.weird", ascii("%PDF-1.7 x")).format().id()).isEqualTo("pdf");
  }

  @Test
  void extensionMustAgreeWithBytes() {
    assertThatThrownBy(() -> readers.forFile("a.pdf", ascii("hello")))
        .isInstanceOf(UnsupportedFormatException.class);
  }

  @Test
  void oleContainerGetsTheLegacyOfficeMessage() {
    byte[] ole = {
      (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1, 0, 1
    };
    assertThatThrownBy(() -> readers.forFile("a.doc", ole))
        .isInstanceOf(UnsupportedFormatException.class)
        .hasMessageContaining(
            "old Office files (.doc, .xls, .ppt) and password-protected Office files aren't supported yet");
  }

  @Test
  void unsupportedMessageListsSupportedExtensions() {
    assertThatThrownBy(() -> readers.forFile("a.xyz", ascii("\u0001\u0002")))
        .isInstanceOf(UnsupportedFormatException.class)
        .hasMessageContaining("this file type isn't supported; supported: pdf, txt");
  }

  @Test
  void noTwoReadersClaimTheSameExtension() {
    var seen = new HashSet<String>();
    for (DocumentFormat f : DocumentReaders.standard().formats()) {
      for (String ext : f.extensions()) {
        assertThat(seen.add(ext)).as("extension " + ext).isTrue();
      }
    }
  }

  @Test
  void everyRegisteredReaderHasAContractTest() throws Exception {
    var registry = DocumentReaders.standard();
    for (DocumentFormat f : registry.formats()) {
      Class<?> reader = registry.byId(f.id()).getClass();
      Class<?> tests = Class.forName(reader.getName() + "Tests");
      assertThat(DocumentReaderContractTests.class).isAssignableFrom(tests);
    }
  }

  @Test
  void linkUsesContentTypeThenUrlExtensionThenSignature() {
    byte[] pdf = ascii("%PDF-1.7 x");
    byte[] text = ascii("hello");
    assertThat(readers.forLink("application/pdf; charset=binary", "http://h/x", pdf).format().id())
        .isEqualTo("pdf");
    assertThat(readers.forLink("text/plain", "http://h/x.pdf", text).format().id()).isEqualTo("txt");
    assertThat(readers.forLink("application/octet-stream", "http://h/a.txt?x=1", text).format().id())
        .isEqualTo("txt");
    assertThat(readers.forLink(null, "http://h/download", pdf).format().id()).isEqualTo("pdf");
  }

  @Test
  void linkWithUnclaimedMediaTypeFallsBackToExtensionThenSignature() {
    byte[] pdf = ascii("%PDF-1.7 x");
    byte[] text = ascii("hello");
    for (String type : List.of("application/x-pdf", "binary/octet-stream", "application/download")) {
      assertThat(readers.forLink(type, "http://h/a.txt", text).format().id()).isEqualTo("txt");
      assertThat(readers.forLink(type, "http://h/download", pdf).format().id()).isEqualTo("pdf");
    }
    assertThatThrownBy(() -> readers.forLink("application/pdf", "http://h/a.txt", text))
        .isInstanceOf(UnsupportedFormatException.class);
  }

  @Test
  void pastedTextIsMarkdown() {
    assertThat(DocumentReaders.standard().forPastedText().format().id()).isEqualTo("md");
  }

  @Test
  void byIdThrowsForUnknownFormat() {
    assertThatThrownBy(() -> readers.byId("nope")).isInstanceOf(UnsupportedFormatException.class);
  }

  @Test
  void probeReadsZipEntriesAndTreatsCorruptZipsAsEmpty() throws Exception {
    var out = new java.io.ByteArrayOutputStream();
    try (var zip = new java.util.zip.ZipOutputStream(out)) {
      zip.putNextEntry(new java.util.zip.ZipEntry("mimetype"));
      zip.write("application/epub+zip".getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
      zip.putNextEntry(new java.util.zip.ZipEntry("other.txt"));
      zip.write("secret".getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    Probe probe = Probe.of(out.toByteArray(), "a.epub", ReadLimits.standard());
    assertThat(probe.isZip()).isTrue();
    assertThat(probe.extension()).isEqualTo("epub");
    assertThat(probe.zipEntries()).containsExactly("mimetype", "other.txt");
    assertThat(probe.zipEntryText("mimetype")).isEqualTo("application/epub+zip");
    assertThat(probe.zipEntryText("other.txt")).isNull();

    Probe corrupt = Probe.of(ascii("PK\u0003\u0004garbage"), null, ReadLimits.standard());
    assertThat(corrupt.isZip()).isTrue();
    assertThat(corrupt.zipEntries()).isEmpty();
    assertThat(corrupt.extension()).isEmpty();
  }

  @Test
  void binarySignaturesAreDetected() {
    for (String s : List.of("%PDF-1.4", "{\\rtf1", "PK\u0003\u0004", "PK\u0005\u0006")) {
      assertThat(Probe.of(ascii(s), null, ReadLimits.standard()).hasBinarySignature()).as(s).isTrue();
    }
    assertThat(Probe.of(ascii("plain"), null, ReadLimits.standard()).hasBinarySignature()).isFalse();
  }

  @Test
  void standardRegistryRoutesHtmlAndEpub() {
    DocumentReaders standard = DocumentReaders.standard();
    byte[] page = "<html><body>x</body></html>".getBytes(StandardCharsets.UTF_8);
    assertThat(standard.forFile("a.HTML", page).format().id()).isEqualTo("html");
    assertThat(standard.forLink("text/html; charset=utf-8", "https://e.org/x", page).format().id())
        .isEqualTo("html");
    byte[] book = Fixtures.epub(List.of(new Fixtures.EpubChapter("a.xhtml", Fixtures.xhtml("<p>x</p>"))), null, null, null);
    assertThat(standard.forFile("book", book).format().id()).isEqualTo("epub");
    assertThatThrownBy(() -> standard.forFile("a.html", "%PDF-1.4 <html>".getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(UnsupportedFormatException.class);
  }

  /** A reader that runs out of memory, as a hostile file can make one do. */
  static final class ExhaustingReader implements DocumentReader {
    @Override
    public DocumentFormat format() {
      return new DocumentFormat("oom", "Exhausting", List.of("oom"), List.of("application/x-oom"), "application/x-oom", true);
    }

    @Override
    public boolean recognizes(Probe probe) {
      return false;
    }

    @Override
    public ReadDocument read(ReadInput input) {
      throw new OutOfMemoryError("Java heap space");
    }
  }

  @Test
  void runningOutOfMemoryWhileReadingIsAnUnreadableFile() {
    ReadInput input = new ReadInput(new byte[] {1, 2, 3}, "a.oom", null, ReadLimits.standard());

    assertThatThrownBy(() -> DocumentReaders.read(new ExhaustingReader(), input))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file could not be read")
        .hasNoCause();
  }
}

