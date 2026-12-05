package dev.alvo.pieria.documents.read;

import java.util.Map;

/**
 * One citable part of a document. Locator keys come from {@code page, slide, title, sheet,
 * firstRow, lastRow, overview, chapter, section}; the map is insertion-ordered.
 */
public record ReadPart(Map<String, Object> locator, String label, String text) {}
