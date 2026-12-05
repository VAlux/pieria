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

class MarkdownReaderTests extends DocumentReaderContractTests {

  private static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Override
  protected DocumentReader reader() {
    return new MarkdownReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(new Fixture("a.md", utf8("# Title\n\nbody\n\n## Setup\n\nsteps\n")));
  }

  @Override
  protected List<byte[]> malformed() {
    return List.of(new byte[] {'#', ' ', 0, 'x'});
  }

  @Test
  void sectionsAreLabelledAndTitleIsTheFirstH1() {
    ReadDocument doc =
        reader()
            .read(
                new ReadInput(
                    utf8("intro\n\n# Guide\n\nbody\n\n## Setup\n\nsteps\n"),
                    "a.md",
                    null,
                    ReadLimits.standard()));
    assertThat(doc.title()).isEqualTo("Guide");
    assertThat(doc.parts()).extracting("label").containsExactly("beginning", "section Guide", "section Setup");
    assertThat(doc.parts().get(0).locator()).isEmpty();
    assertThat(doc.parts().get(2).locator()).containsEntry("section", "Setup");
    assertThat(doc.parts().get(2).text()).isEqualTo("## Setup\n\nsteps");
  }

  @Test
  void noHeadingMeansNoTitle() {
    ReadDocument doc =
        reader().read(new ReadInput(utf8("just text"), "a.md", null, ReadLimits.standard()));
    assertThat(doc.title()).isNull();
    assertThat(doc.parts()).extracting("label").containsExactly("beginning");
  }

  @Test
  void aLongSectionIsSplitIntoNumberedParts() {
    String paragraph = "word ".repeat(300).strip();
    String text = "# Big\n\n" + (paragraph + "\n\n").repeat(8);
    ReadDocument doc =
        reader().read(new ReadInput(utf8(text), "a.md", null, ReadLimits.standard()));
    assertThat(doc.parts().size()).isGreaterThan(1);
    assertThat(doc.parts().get(0).label()).isEqualTo("section Big");
    assertThat(doc.parts().get(1).label()).isEqualTo("section Big, part 2");
    assertThat(doc.parts().get(1).locator()).containsEntry("section", "Big");
  }
}
