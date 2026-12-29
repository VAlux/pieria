package dev.alvo.pieria.freshness;

import dev.alvo.pieria.domain.freshness.Dependency.Target;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the indexed files and symbols a text names. It reads the text as data and prefers silence: a name that fits two
 * things, or stands inside a longer one, matches nothing.
 */
final class DependencyMatcher {

  // Possessive throughout and never starting inside a run, so that time and stack stay flat on any text.
  private static final Pattern URL = Pattern.compile("(?<![A-Za-z0-9+.-])[A-Za-z0-9+.-]++://\\S++");
  private static final Pattern PATH = Pattern.compile("/?+[\\w@$+.-]++(?:/[\\w@$+.-]++)*+");
  private static final Pattern PUNCTUATION = Pattern.compile("(?<![.-])[.-]++$");
  /** At least one qualifier, so an ordinary word never counts as a name. */
  private static final Pattern NAME = Pattern.compile("(?<![\\w$./#])[A-Za-z_$][\\w$]*+(?:[.#][A-Za-z_$][\\w$]*+)++(?![\\w$/#])");

  private final Map<String, Target> byPath = new HashMap<>();
  private final Map<String, Target> byName = new HashMap<>();

  /** Each symbol is labelled with its qualified name, without a parameter count. */
  DependencyMatcher(List<Target> files, List<Target> symbols) {
    Set<String> twice = new HashSet<>();
    for (Target file : files) {
      String ending = file.item().replace('\\', '/');
      while (true) {
        put(byPath, twice, ending, file);
        int slash = ending.indexOf('/');
        if (slash < 0) {
          break;
        }
        ending = ending.substring(slash + 1);
      }
    }
    // A full path is never ambiguous, even when it is also the ending of a longer one. A bare name could mean either.
    files.stream().filter(file -> file.item().replace('\\', '/').contains("/"))
      .forEach(file -> byPath.put(file.item().replace('\\', '/'), file));
    twice.clear();
    symbols.forEach(symbol -> put(byName, twice, symbol.label(), symbol));
  }

  private static void put(Map<String, Target> map, Set<String> twice, String key, Target target) {
    if (!twice.contains(key) && map.putIfAbsent(key, target) != null) {
      map.remove(key);
      twice.add(key);
    }
  }

  /** What {@code content} names, in order. A symbol stands for its file, so the file is not repeated. */
  List<Target> match(String content) {
    String text = URL.matcher(content).replaceAll(" ");
    Set<Target> found = new LinkedHashSet<>();
    Matcher names = NAME.matcher(text);
    while (names.find()) {
      add(found, byName.get(names.group()));
    }
    Set<String> covered = new HashSet<>();
    found.forEach(symbol -> covered.add(symbol.item()));
    Matcher paths = PATH.matcher(text);
    while (paths.find()) {
      String path = PUNCTUATION.matcher(paths.group().replaceFirst("^\\./", "")).replaceFirst("");
      Target file = path.substring(path.lastIndexOf('/') + 1).contains(".") ? byPath.get(path) : null;
      if (file != null && !covered.contains(file.item())) {
        found.add(file);
      }
    }
    return List.copyOf(found);
  }

  private static void add(Set<Target> found, Target target) {
    if (target != null) {
      found.add(target);
    }
  }
}
