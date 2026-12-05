package dev.alvo.pieria.documents.read;

import java.time.Instant;
import java.util.List;

/** A read document. {@code title} and {@code date} may be null. */
public record ReadDocument(String title, Instant date, List<ReadPart> parts) {}
