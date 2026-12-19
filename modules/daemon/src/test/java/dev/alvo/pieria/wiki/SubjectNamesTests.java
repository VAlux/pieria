package dev.alvo.pieria.wiki;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.alvo.pieria.wiki.WikiData.Kind;
import java.util.List;
import org.junit.jupiter.api.Test;

class SubjectNamesTests {

  @Test
  void keyDropsStopWordsSingularizesAndSorts() {
    assertEquals("region ukraine", SubjectNames.key("Regions in Ukraine"));
  }

  @Test
  void keyKeepsDoubleS() {
    assertEquals("class loss", SubjectNames.key("loss class"));
  }

  @Test
  void keyOfCodeIsLowercasedName() {
    assertEquals("app/tensor.java", SubjectNames.key("app/Tensor.java"));
  }

  @Test
  void genericNamesAreRecognised() {
    for (String n : List.of("path", "random", "--seq-length", "42", "ab", "Data")) {
      assertTrue(SubjectNames.generic(n), n);
    }
    assertFalse(SubjectNames.generic("pytorch"));
  }

  @Test
  void namesWithAnEmptyMergeKeyAreGeneric() {
    for (String n : List.of("the", "For", "***", "the and of", "--- ---")) {
      assertEquals("", SubjectNames.key(n), n);
      assertTrue(SubjectNames.generic(n), n);
    }
    assertFalse(SubjectNames.generic("the beatles"));
  }

  @Test
  void pathsAreCode() {
    assertTrue(SubjectNames.codeLike("app/src/main/java/dev/alvo/tensor/tensor.java"));
    assertTrue(SubjectNames.codeLike("ua-railway-stations.txt"));
    assertFalse(SubjectNames.codeLike("pytorch"));
  }

  @Test
  void titleCasesNonCodeOnly() {
    assertEquals(
        "Ukrainian Administrative Regions",
        SubjectNames.title("ukrainian administrative regions", Kind.ENTITY));
    assertEquals("app/Tensor.java", SubjectNames.title("app/Tensor.java", Kind.CODE));
  }

  @Test
  void compactKeyJoinsSpellingsOfOneName() {
    assertEquals(
        List.of("documentreader"),
        java.util.stream.Stream.of(
                "document-readers", "documentreaders", "DocumentReaders", "document readers")
            .map(SubjectNames::compact)
            .distinct()
            .toList());
    assertEquals("class", SubjectNames.compact("class"));
    assertEquals("src/main.java", SubjectNames.compact("src/Main.java"));
  }
}
