package dev.alvo.pieria.documents.read;

/** No registered reader accepts the input. The message is for people. */
public class UnsupportedFormatException extends RuntimeException {

  public UnsupportedFormatException(String message) {
    super(message);
  }
}
