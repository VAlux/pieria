package dev.alvo.pieria.documents.read;

/** The file is of a supported format but cannot be read. The message is for people. */
public class UnreadableDocumentException extends RuntimeException {

  public UnreadableDocumentException(String message) {
    super(message);
  }

  public UnreadableDocumentException(String message, Throwable cause) {
    super(message, cause);
  }
}
