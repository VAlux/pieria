package dev.alvo.pieria.documents.read;

/**
 * Safety limits against hostile files; a defence, not a budget.
 *
 * @param maxZipEntries     entries in one zip package
 * @param maxEntryBytes     inflated bytes of one zip entry
 * @param maxTotalBytes     inflated bytes of a whole zip package, and the most characters any
 *                          document may produce
 * @param maxRepeat         how often an OpenDocument repeat run may expand
 * @param maxCells          non-empty cells (and row slots per sheet) in one workbook
 * @param maxPartChars      characters in one part
 * @param rowsPerPart       spreadsheet data rows in one part
 * @param maxExpansion      characters a document may produce per byte of the file, above
 *                          {@code minTextChars}; see {@link #maxTextChars(long)}
 * @param minTextChars      characters any document may produce whatever its size
 * @param maxMarkupBytes    bytes of one web page or e-book chapter handed to the HTML parser
 * @param maxMarkupElements markup starts ({@code <} before a letter, {@code !}, {@code ?} or
 *                          {@code /}) in one web page, e-book chapter, nav document or NCX; every node
 *                          of the parsed tree, text included, follows from one
 * @param maxPageGlyphs     glyphs drawn on one PDF page, which the PDF text extractor keeps in
 *                          memory until the page ends
 * @param maxDecodedBytes   decoded bytes of one PDF stream, and of the content one PDF page draws
 *                          (its own and that of the forms its resources reach): PDFBox decodes a
 *                          stream whole wherever it reads one, and parses content into tokens before
 *                          any glyph is drawn
 */
public record ReadLimits(
    int maxZipEntries,
    long maxEntryBytes,
    long maxTotalBytes,
    int maxRepeat,
    long maxCells,
    int maxPartChars,
    int rowsPerPart,
    int maxExpansion,
    long minTextChars,
    long maxMarkupBytes,
    int maxMarkupElements,
    int maxPageGlyphs,
    long maxDecodedBytes) {

  public static ReadLimits standard() {
    return new ReadLimits(
        10_000,
        100L << 20,
        200L << 20,
        1_000,
        2_000_000L,
        7_000,
        50,
        50,
        32_000_000L,
        25L << 20,
        500_000,
        500_000,
        32L << 20);
  }

  public ReadLimits withRowsPerPart(int rows) {
    return new ReadLimits(
        maxZipEntries,
        maxEntryBytes,
        maxTotalBytes,
        maxRepeat,
        maxCells,
        maxPartChars,
        rows,
        maxExpansion,
        minTextChars,
        maxMarkupBytes,
        maxMarkupElements,
        maxPageGlyphs,
        maxDecodedBytes);
  }

  /** As these limits, with a different expansion guard; see {@link #maxTextChars(long)}. */
  public ReadLimits withExpansion(int expansion, long minChars) {
    return new ReadLimits(
        maxZipEntries,
        maxEntryBytes,
        maxTotalBytes,
        maxRepeat,
        maxCells,
        maxPartChars,
        rowsPerPart,
        expansion,
        minChars,
        maxMarkupBytes,
        maxMarkupElements,
        maxPageGlyphs,
        maxDecodedBytes);
  }

  /** As these limits, with different bounds on what reaches the HTML parser. */
  public ReadLimits withMarkup(long bytes, int elements) {
    return new ReadLimits(
        maxZipEntries,
        maxEntryBytes,
        maxTotalBytes,
        maxRepeat,
        maxCells,
        maxPartChars,
        rowsPerPart,
        maxExpansion,
        minTextChars,
        bytes,
        elements,
        maxPageGlyphs,
        maxDecodedBytes);
  }

  /** As these limits, with different bounds on PDF pages' glyphs and on decoded PDF streams. */
  public ReadLimits withPdfPages(int glyphs, long contentBytes) {
    return new ReadLimits(
        maxZipEntries,
        maxEntryBytes,
        maxTotalBytes,
        maxRepeat,
        maxCells,
        maxPartChars,
        rowsPerPart,
        maxExpansion,
        minTextChars,
        maxMarkupBytes,
        maxMarkupElements,
        glyphs,
        contentBytes);
  }

  /**
   * The most characters a file of {@code sourceBytes} may produce: {@code maxExpansion} per byte,
   * but never less than {@code minTextChars} and never more than {@code maxTotalBytes}. A few
   * hundred compressed bytes can otherwise decode to hundreds of millions of characters, each part
   * of which would cost a model call.
   */
  public long maxTextChars(long sourceBytes) {
    long scaled =
        maxExpansion > 0 && sourceBytes > Long.MAX_VALUE / maxExpansion
            ? Long.MAX_VALUE
            : Math.max(0, sourceBytes) * Math.max(0, maxExpansion);
    return Math.min(maxTotalBytes, Math.max(scaled, minTextChars));
  }
}
