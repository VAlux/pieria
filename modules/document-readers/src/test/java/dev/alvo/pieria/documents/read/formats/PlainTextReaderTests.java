package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class PlainTextReaderTests extends DocumentReaderContractTests {

  private static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Override
  protected DocumentReader reader() {
    return new PlainTextReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(new Fixture("a.txt", utf8("Hello\n\nWorld")));
  }

  @Override
  protected List<byte[]> malformed() {
    return List.of(new byte[] {'a', 0, 'b'});
  }

  @Test
  void paragraphsArePackedToThePartLimit() {
    String paragraph = "word ".repeat(300).strip();
    String text = String.join("\n\n", java.util.Collections.nCopies(5, paragraph));
    ReadDocument doc =
        reader().read(new ReadInput(utf8(text), "a.txt", null, ReadLimits.standard()));
    assertThat(doc.title()).isNull();
    assertThat(doc.parts()).extracting("label").containsExactly("part 1", "part 2");
    assertThat(doc.parts().get(0).locator()).isEmpty();
    assertThat(doc.parts().get(0).text())
        .isEqualTo(String.join("\n\n", java.util.Collections.nCopies(4, paragraph)));
    assertThat(doc.parts().get(1).text()).isEqualTo(paragraph);
  }

  @Test
  void windowsLineEndingsAreNormalized() {
    ReadDocument doc =
        reader().read(new ReadInput(utf8("a\r\n\r\nb"), "a.txt", null, ReadLimits.standard()));
    assertThat(doc.parts()).hasSize(1);
    assertThat(doc.parts().getFirst().text()).isEqualTo("a\n\nb");
  }

  @Test
  void blankFileHasNoParts() {
    ReadDocument doc =
        reader().read(new ReadInput(utf8("  \n"), "a.txt", null, ReadLimits.standard()));
    assertThat(doc.parts()).isEmpty();
  }

  @Test
  void aLargeOrdinaryTextFileIsReadUnderTheExpansionGuard() {
    java.util.Random random = new java.util.Random(7);
    StringBuilder text = new StringBuilder();
    while (text.length() < 2_000_000) {
      for (int i = 0, n = 3 + random.nextInt(8); i < n; i++) {
        text.append((char) ('a' + random.nextInt(26)));
      }
      text.append(random.nextInt(12) == 0 ? "\n\n" : " ");
    }
    ReadLimits limits = ReadLimits.standard().withExpansion(50, 0);

    ReadDocument doc = reader().read(new ReadInput(utf8(text.toString()), "big.txt", null, limits));

    assertThat(doc.parts()).hasSizeGreaterThan(250);
  }
}
