package dev.alvo.pieria.wiki;

import dev.alvo.pieria.wiki.WikiData.Kind;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/** Name normalization for subject resolution: filtering, merge keys and titles. */
public final class SubjectNames {

  public static final Set<String> STOP =
      Set.of(
          "data", "path", "paths", "file", "files", "command", "commands", "value", "values",
          "name", "names", "user", "users", "random", "type", "types", "item", "items", "list",
          "result", "results", "output", "input", "option", "options", "thing", "things", "error",
          "errors", "default", "example", "examples", "test", "tests", "method", "function",
          "class", "field", "parameter", "parameters", "argument", "arguments");

  private static final Set<String> STOP_WORDS =
      Set.of("the", "a", "an", "of", "in", "for", "on", "to", "and", "with");

  private static final List<String> CODE_SUFFIXES =
      List.of(".java", ".kt", ".ts", ".py", ".md", ".txt", ".json", ".sh", ".sql");

  private SubjectNames() {}

  /**
   * True for a name that must never become a subject, including one whose merge key is empty (only stop words
   * or punctuation): every such name would otherwise share the key "" and merge into one subject.
   */
  public static boolean generic(String name) {
    String n = name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
    return n.length() < 3
        || n.startsWith("-")
        || n.chars().allMatch(c -> Character.isDigit(c) || c == '.' || c == ',')
        || STOP.contains(n)
        || key(n).isEmpty();
  }

  /** True for a path or a file name. */
  public static boolean codeLike(String name) {
    String n = name.strip().toLowerCase(Locale.ROOT);
    return n.contains("/") || CODE_SUFFIXES.stream().anyMatch(n::endsWith);
  }

  /** The merge key: sorted singular tokens without stop words; the lowercased name for code. */
  public static String key(String name) {
    if (codeLike(name)) {
      return name.strip().toLowerCase(Locale.ROOT);
    }
    TreeSet<String> tokens = new TreeSet<>();
    for (String raw : name.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{Nd}]+")) {
      if (raw.isEmpty() || STOP_WORDS.contains(raw)) {
        continue;
      }
      tokens.add(singular(raw));
    }
    return String.join(" ", tokens);
  }

  /**
   * The compact merge key: lowercase letters and digits only, one trailing {@code s} dropped from a name longer
   * than four characters that does not end in {@code ss}. It joins spellings that differ only in separators
   * or case ("document-readers", "DocumentReaders"). Code keeps its {@link #key}.
   */
  public static String compact(String name) {
    if (codeLike(name)) {
      return key(name);
    }
    StringBuilder sb = new StringBuilder();
    name.toLowerCase(Locale.ROOT).codePoints()
        .filter(Character::isLetterOrDigit)
        .forEach(sb::appendCodePoint);
    String c = sb.toString();
    return c.length() > 4 && c.endsWith("s") && !c.endsWith("ss") ? c.substring(0, c.length() - 1) : c;
  }

  /** Title-cases word by word for non-code subjects; code is verbatim. */
  public static String title(String name, Kind kind) {
    String stripped = name.strip();
    if (kind == Kind.CODE) {
      return stripped;
    }
    return String.join(
        " ",
        Arrays.stream(stripped.split(" "))
            .map(w -> w.isEmpty() ? w : w.substring(0, 1).toUpperCase(Locale.ROOT) + w.substring(1))
            .toList());
  }

  private static String singular(String token) {
    if (token.length() > 3 && token.endsWith("s") && !token.endsWith("ss")) {
      return token.substring(0, token.length() - 1);
    }
    return token;
  }
}
