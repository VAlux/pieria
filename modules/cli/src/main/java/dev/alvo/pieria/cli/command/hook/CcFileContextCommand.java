package dev.alvo.pieria.cli.command.hook;

import dev.alvo.pieria.api.request.ContextRequest;
import dev.alvo.pieria.api.request.ContextRequest.Delivery;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.cli.modules.filecontext.CheckoutPaths;
import dev.alvo.pieria.cli.modules.filecontext.ContextWindows;
import dev.alvo.pieria.cli.modules.filecontext.FileBinding;
import dev.alvo.pieria.cli.modules.filecontext.FileBindings;
import dev.alvo.pieria.cli.modules.hook.HarnessHookSpec;
import dev.alvo.pieria.cli.modules.hook.HookInput;
import dev.alvo.pieria.cli.modules.hook.HookOutcome;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.client.ClientIdentity;
import dev.alvo.pieria.client.ProfileClient;
import dev.alvo.pieria.mapping.Worktree;
import picocli.CommandLine.Command;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Tells Claude Code what a person tied to the file it just read or changed. It is silent on every doubt and every failure:
 * no text, no message, exit code 0. It never judges or changes the tool call it follows. The first daemon it could reach is
 * the one the person bound the checkout to, so nothing here reads the environment or the repository for a destination.
 */
@Command(name = "file-context", description = "Claude Code file context hook.")
public final class CcFileContextCommand extends AbstractHookCommand {

  static final int MAX_BYTES = 6000;
  static final String LEAD = "[pieria] Tied by a person to the file you just opened or changed, for your next step:\n";
  /** Together with {@link #LEAD}, at most 600 tokens. */
  static final int TOKEN_BUDGET = 570;
  /** Kept back from the lookup for writing the answer and confirming it. */
  private static final int RESERVED_MS = 40;
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final long started = System.nanoTime();
  private Delivered delivered;

  private record Delivered(ProfileClient client, FileBinding binding, String id) {
  }

  @Override
  protected HookOutcome execute() {
    try {
      HookInput input = HookInput.readLenient(System.in);
      if (input.sessionId() == null || input.hookEventName() == null) {
        return HookOutcome.ok();
      }
      return switch (input.hookEventName()) {
        case "SessionStart", "PreCompact" -> {
          ContextWindows.ofUser().renew(input.sessionId());
          yield HookOutcome.ok();
        }
        case "PostToolUse" -> lookUp(input);
        default -> HookOutcome.ok();
      };
    } catch (Exception e) {
      // The message could name a file, and the harness may keep what a hook prints.
      return HookOutcome.ok();
    }
  }

  private HookOutcome lookUp(HookInput input) throws Exception {
    if (input.cwd() == null || input.toolInput() == null) {
      return HookOutcome.ok();
    }
    JsonNode arguments = JSON.readTree(input.toolInput());
    JsonNode file = arguments.path(arguments.has("file_path") ? "file_path" : "notebook_path");
    FileBinding binding = FileBindings.ofUser().around(Path.of(input.cwd()), HarnessHookSpec.CLAUDE_CODE.id()).orElse(null);
    if (binding == null || !file.isString() || !Path.of(file.asString()).isAbsolute()) {
      return HookOutcome.ok();
    }
    String path = CheckoutPaths.relative(binding.root(), Path.of(file.asString())).orElse(null);
    if (path == null) {
      return HookOutcome.ok();
    }
    ProfileClient client = new ProfileClient(binding.daemonUrl(),
      new ClientIdentity("hook", HarnessHookSpec.CLAUDE_CODE.id(), "hook", BuildInfo.current()));
    var request = new ContextRequest(null, TOKEN_BUDGET, null, null, null, null, Delivery.UNSEEN, input.sessionId(),
      ContextWindows.ofUser().current(input.sessionId()), Worktree.id(binding.root()).orElse(null), input.agentId(), null, null,
      binding.repository(), List.of(path), ContextRequest.FILE_MODE);
    long left = left(binding) - RESERVED_MS;
    ContextResponse answer = within(left, () -> client.context(binding.profile(), request, Duration.ofMillis(left)));
    if (answer.deliveryId() == null || answer.pieces() == null || answer.pieces().isEmpty()) {
      return HookOutcome.ok();
    }
    delivered = new Delivered(client, binding, answer.deliveryId());
    String text = LEAD + answer.text();
    if (text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
      handedOver(false);
      return HookOutcome.ok();
    }
    var output = JSON.createObjectNode();
    output.putObject("hookSpecificOutput").put("hookEventName", "PostToolUse").put("additionalContext", text);
    return new HookOutcome.Ok(JSON.writeValueAsString(output));
  }

  /** Confirms the handoff, or gives the claim back. When time is up or this fails, the claim lapses and the text comes again. */
  @Override
  protected void handedOver(boolean printed) {
    try {
      long left = left(delivered.binding);
      within(left, () -> {
        delivered.client.settleContext(delivered.binding.profile(), delivered.id, printed, Duration.ofMillis(left));
        return null;
      });
    } catch (Exception e) {
      // See above.
    }
  }

  private long left(FileBinding binding) {
    return binding.timeoutMs() - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
  }

  /** Bounds the whole call. An HTTP timeout alone ends once the headers are in, and a slow body could follow. */
  private static <T> T within(long millis, Callable<T> call) throws Exception {
    if (millis <= 0) {
      throw new IOException("out of time");
    }
    var task = new FutureTask<>(call);
    Thread.ofVirtual().start(task);
    return task.get(millis, TimeUnit.MILLISECONDS);
  }

  @Override
  protected String label() {
    return "pieria/claude-code-file-context";
  }
}
