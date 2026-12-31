package dev.alvo.pieria.domain.code;

import java.time.Instant;

/** A folder a profile scanned. {@code scannedAt} is when the last complete scan began, or null. */
public record CodeCheckout(String repository, String root, Instant scannedAt) {
}
