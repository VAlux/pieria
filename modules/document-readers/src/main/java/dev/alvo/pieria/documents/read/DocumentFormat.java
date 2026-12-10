package dev.alvo.pieria.documents.read;

import java.util.List;

/**
 * Describes a supported format.
 *
 * @param id stored in {@code documents.format}
 * @param displayName used in the provenance line and the console
 * @param extensions lower-case, no dot
 * @param mediaTypes what a link's Content-Type may say
 * @param originalMediaType served with the original
 * @param inlineViewable true only when the original opens in the browser
 */
public record DocumentFormat(
    String id,
    String displayName,
    List<String> extensions,
    List<String> mediaTypes,
    String originalMediaType,
    boolean inlineViewable) {}
