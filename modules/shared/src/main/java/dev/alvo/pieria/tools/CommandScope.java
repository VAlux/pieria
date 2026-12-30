package dev.alvo.pieria.tools;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * What a shell command line says about the work it belongs to, read from the text alone: nothing is run and nothing is
 * looked up. Shared so that a remedy and a request for one are described in the same words.
 *
 * @param module the one build target the command names, as a relative path, or null when it names none or several
 * @param stack  the build tools it runs, sorted
 */
public record CommandScope(String module, List<String> stack) {

  private static final Pattern SEPARATOR = Pattern.compile("&&|\\|\\||[;|\\n]");
  private static final Pattern ASSIGNMENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*=.*");
  private static final Pattern GRADLE_TASK = Pattern.compile("(?<!\\S):((?:[\\w.-]+:)*[\\w.-]+):[\\w.-]+(?!\\S)");
  private static final Pattern MAVEN_PROJECT = Pattern.compile("(?<!\\S)(?:-pl|--projects)[ =]([\\w./-]+)(?!\\S)");
  private static final Map<String, String> TOOLS = Map.ofEntries(Map.entry("gradle", "gradle"), Map.entry("gradlew", "gradle"),
    Map.entry("mvn", "maven"), Map.entry("mvnw", "maven"), Map.entry("npm", "npm"), Map.entry("npx", "npm"),
    Map.entry("pnpm", "pnpm"), Map.entry("yarn", "yarn"), Map.entry("cargo", "cargo"), Map.entry("go", "go"),
    Map.entry("python", "python"), Map.entry("python3", "python"), Map.entry("pytest", "python"), Map.entry("pip", "python"),
    Map.entry("dotnet", "dotnet"), Map.entry("make", "make"), Map.entry("docker", "docker"), Map.entry("sbt", "sbt"),
    Map.entry("bazel", "bazel"), Map.entry("swift", "swift"));

  public static CommandScope of(String command) {
    if (command == null || command.isBlank()) return new CommandScope(null, List.of());
    TreeSet<String> stack = new TreeSet<>();
    TreeSet<String> modules = new TreeSet<>();
    for (String part : SEPARATOR.split(command)) {
      String tool = tool(part);
      if (tool == null) continue;
      stack.add(tool);
      Pattern target = tool.equals("gradle") ? GRADLE_TASK : tool.equals("maven") ? MAVEN_PROJECT : null;
      if (target == null) continue;
      Matcher named = target.matcher(part);
      while (named.find()) modules.add(modulePath(named.group(1)));
    }
    return new CommandScope(modules.size() == 1 ? modules.first() : null, List.copyOf(stack));
  }

  /** {@code :a:b} and {@code a/b} name the same module. */
  public static String modulePath(String name) {
    return Arrays.stream(name.strip().split("[:/]")).filter(part -> !part.isEmpty() && !part.equals("."))
      .collect(Collectors.joining("/"));
  }

  private static String tool(String part) {
    for (String word : part.strip().split("\\s+")) {
      if (ASSIGNMENT.matcher(word).matches()) continue;
      String name = word.substring(word.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
      return TOOLS.get(name.endsWith(".bat") ? name.substring(0, name.length() - 4) : name);
    }
    return null;
  }
}
