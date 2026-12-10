package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.util.List;

/**
 * Counts what one document produces against the read limits: characters against
 * {@link ReadLimits#maxTextChars(long)} for the file's size (so every reader shares the expansion
 * guard), and, for the spreadsheet readers, non-empty cells across a workbook and row slots within a
 * sheet.
 */
public final class CellBudget {

  public static final String TOO_LARGE = "the file is too large to read safely";
  public static final String EXPANDS =
      "this file expands to far more text than its size — refusing to read it safely";

  private final long max;
  private final long maxChars;
  private final String tooManyChars;
  private long nonEmpty;
  private long chars;
  private long slots;

  /** A budget for the document read from {@code input}. */
  public CellBudget(ReadInput input) {
    this(input.limits(), input.bytes().length);
  }

  /** A budget for a document read from {@code sourceBytes} bytes. */
  public CellBudget(ReadLimits limits, long sourceBytes) {
    this.max = limits.maxCells();
    this.maxChars = limits.maxTextChars(sourceBytes);
    this.tooManyChars = maxChars < limits.maxTotalBytes() ? EXPANDS : TOO_LARGE;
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

  public void chars(long count) {
    chars += count;
    if (chars > maxChars) {
      throw new UnreadableDocumentException(tooManyChars);
    }
  }

  /** Charges the text of every part, for readers that build their parts in one go; returns them. */
  public List<ReadPart> parts(List<ReadPart> parts) {
    for (ReadPart part : parts) {
      chars(part.text().length());
    }
    return parts;
  }
}
