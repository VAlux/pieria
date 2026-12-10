package dev.alvo.pieria.tools.net;

/** A host the crawler may not contact, because of where it resolves. */
public final class BlockedAddressException extends RuntimeException {

  public BlockedAddressException(String message) {
    super(message);
  }
}
