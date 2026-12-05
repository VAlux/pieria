package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;

/**
 * Counts non-empty cells and characters across a workbook, and row slots within a sheet, against
 * the read limits. Shared by the spreadsheet readers.
 */
public final class CellBudget {

  public static final String TOO_LARGE = "the file is too large to read safely";

  private final long max;
  private final long maxChars;
  private long nonEmpty;
  private long chars;
  private long slots;

  public CellBudget(ReadLimits limits) {
    this.max = limits.maxCells();
    this.maxChars = limits.maxTotalBytes();
  }

  public void newSheet() {
    slots = 0;
  }

  public void nonEmpty() {
    if (++nonEmpty > max) {
      throw new UnreadableDocumentException(TOO_LARGE);
    }
  }

  public void slots(long count) {
    slots += count;
    if (slots > max) {
      throw new UnreadableDocumentException(TOO_LARGE);
    }
  }

  public void chars(int count) {
    chars += count;
    if (chars > maxChars) {
      throw new UnreadableDocumentException(TOO_LARGE);
    }
  }
}
