package dev.alvo.pieria.documents.read.support;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import org.junit.jupiter.api.Test;

class CellBudgetTests {

  @Test
  void textBeyondFiftyCharactersPerSourceByteIsAnExpansion() {
    CellBudget budget = new CellBudget(ReadLimits.standard().withExpansion(50, 0), 100);

    assertThatCode(() -> budget.chars(5_000)).doesNotThrowAnyException();
    assertThatThrownBy(() -> budget.chars(1))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage(CellBudget.EXPANDS);
  }

  @Test
  void textBeyondTheTotalLimitIsTooLarge() {
    ReadLimits standard = ReadLimits.standard();
    CellBudget budget = new CellBudget(standard, standard.maxTotalBytes());

    assertThatThrownBy(() -> budget.chars((int) standard.maxTotalBytes() + 1))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage(CellBudget.TOO_LARGE);
  }
}
