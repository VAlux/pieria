package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class DelimitedTextReaderTests extends DocumentReaderContractTests {

  private static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  private static ReadDocument readCsv(String text) {
    return DelimitedTextReader.csv()
        .read(new ReadInput(utf8(text), "a.csv", null, ReadLimits.standard()));
  }

  @Override
  protected DocumentReader reader() {
    return DelimitedTextReader.csv();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(new Fixture("a.csv", utf8("name,qty\nbolt,3\nnut,4\n")));
  }

  @Override
  protected List<byte[]> malformed() {
    return List.of(new byte[] {'a', ',', 0, 'b'});
  }

  /** The TSV instance is registered too, so it gets the same contract. */
  @Nested
  class Tsv extends DocumentReaderContractTests {
    @Override
    protected DocumentReader reader() {
      return DelimitedTextReader.tsv();
    }

    @Override
    protected List<Fixture> fixtures() {
      return List.of(new Fixture("a.tsv", utf8("name\tqty\nbolt\t3\n")));
    }

    @Override
    protected List<byte[]> malformed() {
      return List.of(new byte[] {'a', '\t', 0, 'b'});
    }

    @Test
    void tabIsTheDelimiterAndCommasAreData() {
      ReadDocument doc =
          reader()
              .read(
                  new ReadInput(
                      utf8("a,b\tc\n1,2\t3\n"), "a.tsv", null, ReadLimits.standard()));
      assertThat(doc.parts().get(0).text()).contains("Columns: a,b, c");
      assertThat(doc.parts().get(1).text()).isEqualTo("Row 2 — a,b: 1,2; c: 3");
    }
  }

  @Test
  void quotedFieldsWithCommasQuotesAndNewlines() {
    ReadDocument doc = readCsv("h1,h2\na,\"b, \"\"c\"\"\nd\"");
    assertThat(doc.parts().get(1).text()).isEqualTo("Row 2 — h1: a; h2: b, \"c\"\nd");
  }

  @Test
  void semicolonDelimiterDetected() {
    ReadDocument doc = readCsv("a;b;c\n1;2;3");
    assertThat(doc.parts().get(0).text()).contains("Columns: a, b, c");
  }

  @Test
  void commaWinsWhenItIsAsFrequentAsSemicolon() {
    ReadDocument doc = readCsv("a,b;c\n1,2;3");
    assertThat(doc.parts().get(0).text()).contains("Columns: a, b;c");
  }

  @Test
  void headerIsRowOne() {
    ReadDocument doc = readCsv("a,b\r\n1,2\r\n\r\n3,4\r\n");
    assertThat(doc.title()).isNull();
    assertThat(doc.parts().get(1).label()).isEqualTo("rows 2–4");
    assertThat(doc.parts().get(1).locator()).containsEntry("firstRow", 2).containsEntry("lastRow", 4);
    assertThat(doc.parts().get(1).text()).isEqualTo("Row 2 — a: 1; b: 2\nRow 4 — a: 3; b: 4");
  }

  @Test
  void parsingStopsOnceFieldsExceedMaxCells() {
    var limits = new ReadLimits(10, 1, 1, 1, 5, 7_000, 50, 50, 32_000_000L, 25L << 20, 500_000, 500_000, 32L << 20);
    String text = "a,b,c\n,,\n,,\n";
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                DelimitedTextReader.csv()
                    .read(new ReadInput(utf8(text), "a.csv", null, limits)))
        .isInstanceOf(dev.alvo.pieria.documents.read.UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }

  @Test
  void emptyFileHasNoParts() {
    assertThat(readCsv("").parts()).isEmpty();
  }
}
