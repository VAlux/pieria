package dev.alvo.pieria.documents.read;

/** One reader per document format: decides from a {@link Probe} and turns bytes into parts. */
public interface DocumentReader {

  DocumentFormat format();

  /** Do the bytes look like this format? Must not throw. */
  boolean recognizes(Probe probe);

  ReadDocument read(ReadInput input) throws UnreadableDocumentException;

  /**
   * True when the format has a reliable binary signature, so it may be detected without its
   * extension.
   */
  default boolean signatureOnly() {
    return false;
  }
}
