package dev.alvo.pieria.documents.read;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

/** Behaviour every reader must have; each reader's test class extends this. */
public abstract class DocumentReaderContractTests {

  public record Fixture(String fileName, byte[] bytes) {}

  protected abstract DocumentReader reader();

  protected abstract List<Fixture> fixtures();

  /** Truncated or broken inputs of this format. */
  protected abstract List<byte[]> malformed();

  private ReadInput input(Fixture f) {
    return new ReadInput(f.bytes(), f.fileName(), null, ReadLimits.standard());
  }

  @Test
  void recognizesItsOwnFixtures() {
    for (Fixture f : fixtures()) {
      assertThat(reader().recognizes(Probe.of(f.bytes(), f.fileName(), ReadLimits.standard())))
          .as(f.fileName())
          .isTrue();
    }
  }

  @Test
  void partsAreNonBlankLabelledAndWithinTheSizeLimit() {
    int max = ReadLimits.standard().maxPartChars();
    for (Fixture f : fixtures()) {
      ReadDocument doc = reader().read(input(f));
      assertThat(doc.parts()).as(f.fileName()).isNotEmpty();
      for (ReadPart part : doc.parts()) {
        assertThat(part.text()).isNotBlank();
        assertThat(part.label()).isNotBlank();
        assertThat(part.text().length()).isLessThanOrEqualTo(max);
      }
    }
  }

  @Test
  void readingIsDeterministic() {
    for (Fixture f : fixtures()) {
      assertThat(reader().read(input(f))).isEqualTo(reader().read(input(f)));
    }
  }

  @Test
  void malformedInputIsUnreadable() {
    for (byte[] bad : malformed()) {
      assertThatThrownBy(
              () -> reader().read(new ReadInput(bad, "bad", null, ReadLimits.standard())))
          .isInstanceOf(UnreadableDocumentException.class);
    }
  }

  @Test
  void doesNotRecognizeOtherSignatures() throws IOException {
    var empty = new ByteArrayOutputStream();
    new ZipOutputStream(empty).close();
    List<byte[]> others =
        List.of(
            "%PDF-1.4".getBytes(StandardCharsets.ISO_8859_1),
            empty.toByteArray(),
            "{\\rtf1".getBytes(StandardCharsets.ISO_8859_1));
    String own = reader().format().id();
    for (byte[] other : others) {
      Probe probe = Probe.of(other, null, ReadLimits.standard());
      boolean owns =
          (own.equals("pdf") && probe.startsWithAscii("%PDF-"))
              || (own.equals("rtf") && probe.startsWithAscii("{\\rtf"));
      if (!owns) {
        assertThat(reader().recognizes(probe)).as(own).isFalse();
      }
    }
  }

  /** The expansion guard is charged by every reader, so a reader that forgets it is caught here. */
  @Test
  void textBeyondTheExpansionGuardIsRefused() {
    ReadLimits none = ReadLimits.standard().withExpansion(0, 0);
    for (Fixture f : fixtures()) {
      assertThatThrownBy(() -> reader().read(new ReadInput(f.bytes(), f.fileName(), null, none)))
          .as(f.fileName())
          .isInstanceOf(UnreadableDocumentException.class)
          .hasMessage(EXPANDS);
    }
  }

  /** The refusal people see for a file that decodes to far more text than its size allows. */
  protected static final String EXPANDS =
      "this file expands to far more text than its size — refusing to read it safely";
}
