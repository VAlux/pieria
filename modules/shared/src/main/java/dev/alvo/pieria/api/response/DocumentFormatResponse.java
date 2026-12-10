package dev.alvo.pieria.api.response;

import java.util.List;

/** An accepted document format; {@code inlineViewable} is true when its original opens in the browser. */
public record DocumentFormatResponse(String id, String displayName, List<String> extensions, boolean inlineViewable) {
}
