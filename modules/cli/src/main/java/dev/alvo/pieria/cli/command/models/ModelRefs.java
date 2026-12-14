package dev.alvo.pieria.cli.command.models;

import java.util.Set;

/** Parses {@code <provider>/<model>}: the provider ends at the first slash, so a model may hold {@code /} and {@code :}. */
final class ModelRefs {

  record Ref(String provider, String model) {
  }

  static final Set<String> SLOTS = Set.of("small", "big", "embedding");

  private ModelRefs() {
  }

  static Ref parse(String text) {
    int slash = text == null ? -1 : text.indexOf('/');
    if (slash <= 0 || slash == text.length() - 1) {
      throw new IllegalArgumentException("Expected <provider>/<model>, got '" + text + "'.");
    }
    return new Ref(text.substring(0, slash), text.substring(slash + 1));
  }

  static String slot(String slot) {
    if (!SLOTS.contains(slot)) {
      throw new IllegalArgumentException("Unknown slot '" + slot + "'. Use small, big or embedding.");
    }
    return slot;
  }
}
