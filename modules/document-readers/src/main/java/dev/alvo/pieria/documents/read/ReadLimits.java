package dev.alvo.pieria.documents.read;

/** Safety limits against hostile files; a defence, not a budget. */
public record ReadLimits(
    int maxZipEntries,
    long maxEntryBytes,
    long maxTotalBytes,
    int maxRepeat,
    long maxCells,
    int maxPartChars,
    int rowsPerPart) {

  public static ReadLimits standard() {
    return new ReadLimits(10_000, 100L << 20, 200L << 20, 1_000, 2_000_000L, 7_000, 50);
  }

  public ReadLimits withRowsPerPart(int rows) {
    return new ReadLimits(
        maxZipEntries, maxEntryBytes, maxTotalBytes, maxRepeat, maxCells, maxPartChars, rows);
  }
}
