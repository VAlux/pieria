package dev.alvo.pieria.cli.modules.filecontext;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.harness.HookCommandLine;
import dev.alvo.pieria.cli.modules.harness.JsonConfigMerger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Claude Code hooks behind file context, in the project's {@code .claude/settings.local.json}: that file is the
 * person's own and is not shared with the repository. Everything else in it stays as it is.
 *
 * <p>Claude Code shows {@code additionalContext} of a tool event beside the tool's result, so the text reaches the model
 * after that call and before its next step. A file is normally read before it is changed, which is why reading counts too.
 */
public final class ClaudeCodeFileHook {

  private static final String COMMAND = "hook claude-code file-context";
  /** Event to matcher. The last two only tell when the context window loses text. */
  private static final Map<String, String> EVENTS = new LinkedHashMap<>() {{
    put("PostToolUse", "Read|Edit|Write|MultiEdit|NotebookEdit");
    put("SessionStart", "");
    put("PreCompact", "");
  }};
  /** Seconds. The hook gives up by itself much earlier; this only bounds a process that hangs. */
  private static final int KILL_AFTER = 6;

  private final JsonConfigMerger json = new JsonConfigMerger();

  public static Path settings(Path projectDir) {
    return projectDir.resolve(".claude").resolve("settings.local.json");
  }

  public void install(Path projectDir, String cliCommand, Logger log) throws IOException {
    Path file = settings(projectDir);
    ObjectNode root = json.load(file);
    ObjectNode hooks = json.childObject(root, "hooks");
    EVENTS.forEach((event, matcher) -> {
      ArrayNode groups = json.childArray(hooks, event);
      removeOwn(groups);
      ObjectNode group = groups.addObject().put("matcher", matcher);
      group.putArray("hooks").addObject().put("type", "command")
        .put("command", HookCommandLine.of(cliCommand, COMMAND)).put("timeout", KILL_AFTER);
    });
    json.save(file, root, false, log);
  }

  /** Writes only when one of these hooks was there. */
  public void uninstall(Path projectDir, Logger log) throws IOException {
    Path file = settings(projectDir);
    if (!Files.exists(file)) {
      return;
    }
    ObjectNode root = json.load(file);
    if (!(root.get("hooks") instanceof ObjectNode hooks)) {
      return;
    }
    boolean changed = false;
    for (String event : List.copyOf(hooks.propertyNames())) {
      if (hooks.get(event) instanceof ArrayNode groups && removeOwn(groups)) {
        changed = true;
        if (groups.isEmpty()) {
          hooks.remove(event);
        }
      }
    }
    if (changed) {
      if (hooks.isEmpty()) {
        root.remove("hooks");
      }
      json.save(file, root, false, log);
    }
  }

  private static boolean removeOwn(ArrayNode groups) {
    boolean changed = false;
    for (int i = groups.size() - 1; i >= 0; i--) {
      if (!(groups.get(i).get("hooks") instanceof ArrayNode handlers)) {
        continue;
      }
      boolean own = false;
      for (int j = handlers.size() - 1; j >= 0; j--) {
        JsonNode command = handlers.get(j).get("command");
        if (command != null && command.isString() && command.asString().endsWith(COMMAND)) {
          handlers.remove(j);
          own = true;
        }
      }
      if (own && handlers.isEmpty()) {
        groups.remove(i);
      }
      changed |= own;
    }
    return changed;
  }
}
