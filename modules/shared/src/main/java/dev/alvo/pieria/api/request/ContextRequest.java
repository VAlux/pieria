package dev.alvo.pieria.api.request;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.tools.CommandScope;
import dev.alvo.pieria.tools.CommandSignature;
import dev.alvo.pieria.tools.RepoPath;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * A bounded evidence request. The token budget applies to the complete rendered text.
 *
 * @param query      what to look for. It may be left out when {@code paths} are given
 * @param delivery   {@code unseen} leaves out what this context window already received; null means {@code all}
 * @param sessionId  the caller's session, required with {@code unseen}
 * @param generation the caller's id for the current context window, required with {@code unseen}. It must change
 *                   whenever the window loses text, as on compaction
 * @param worktree   an opaque id of the checkout the caller works in, if it knows one
 * @param subagent   the subagent asking, if it is one
 * @param usage      asks for a receipt, if the space counts how its memories are used; null asks for none
 * @param work       the command, module and failure at hand; null leaves remedies to ordinary search
 * @param repositoryId the checkout {@code paths} belong to; needed when several hold a match
 * @param paths      repository-relative files or folders in scope. What a person tied to them comes first
 * @param mode       {@code file} is for automatic calls: only {@code paths}, only the profile's own memories, no model
 */
public record ContextRequest(
  String query,
  @JsonDeserialize(using = Budget.class) @Min(1) @Max(MAX_BUDGET) Integer tokenBudget,
  String asOf,
  String knownAsOf,
  List<@NotBlank @Pattern(regexp = MemoryOrigin.SOURCE_ID_REGEX) String> includeSources,
  List<@NotBlank @Pattern(regexp = MemoryOrigin.SOURCE_ID_REGEX) String> excludeSources,
  Delivery delivery,
  @Size(max = MAX_ID) String sessionId,
  @Size(max = MAX_ID) String generation,
  @Size(max = MAX_ID) String worktree,
  @Size(max = MAX_ID) String subagent,
  @Valid Work work,
  @Valid Usage usage,
  @Pattern(regexp = REPOSITORY_REGEX) String repositoryId,
  @Size(max = MAX_PATHS) List<@NotBlank @Size(max = RepoPath.MAX_LENGTH) @Pattern(regexp = RepoPath.REGEX) String> paths,
  @Pattern(regexp = FILE_MODE) String mode) {

  public static final int DEFAULT_BUDGET = 1500;
  public static final int MAX_BUDGET = 16384;
  public static final int MAX_PATHS = 20;
  public static final String FILE_MODE = "file";
  static final String REPOSITORY_REGEX = "[0-9a-f-]{32,36}";
  static final String ROLE_REGEX = "[a-z][a-z0-9-]{0,31}";
  private static final int MAX_ID = 256;

  /**
   * What the caller is working on, so that a remedy for exactly this failure can lead the answer. A field left out never
   * satisfies a remedy that depends on it.
   *
   * @param commandSignature the command, as {@code CommandSignature} writes it
   * @param module           the module's repository-relative path
   * @param stack            build tools and languages in use
   * @param failure          the class of the failure, such as {@code test.failed}
   */
  public record Work(
    @NotBlank @Size(max = 1024) @Pattern(regexp = "[a-z0-9_]+(-[a-z0-9_]+)*+") String commandSignature,
    @Size(min = 1, max = MAX_ID) @Pattern(regexp = "(?!.*(^|/)\\.{0,2}(/|$))[\\w@+.-]+(/[\\w@+.-]+)*+") String module,
    @Size(max = 16) List<@NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9+#.-]{0,31}") String> stack,
    @Pattern(regexp = "[a-z]+(\\.[a-z]+){0,3}") @Size(max = 64) String failure,
    @Pattern(regexp = ROLE_REGEX) String role) {

    /**
     * What the arguments and the command's own words say. The command is only read, never run, and an unknown field
     * stays out rather than being guessed.
     *
     * @param module the module, or null to use the one the command names
     * @param stack  tools and languages to add to the ones the command runs, or null
     */
    public static Work of(String command, String module, List<String> stack, String failure, String role) {
      CommandScope scope = CommandScope.of(command);
      TreeSet<String> tools = new TreeSet<>(scope.stack());
      if (stack != null) tools.addAll(stack);
      return new Work(CommandSignature.of("Bash", command),
        module == null ? scope.module() : CommandScope.modulePath(module), List.copyOf(tools), failure, role);
    }
  }

  /**
   * A client that confirms the handoff and may report what it did with the pieces.
   *
   * @param run     an opaque random name for the caller's current run, so repeated deliveries count once
   * @param reports which of {@code mentioned} and {@code applied} the client reports when they happen
   */
  public record Usage(@Pattern(regexp = "[A-Za-z0-9_-]{8,64}") String run,
                      @Size(max = 2) List<@NotNull @Pattern(regexp = "mentioned|applied") String> reports) {
    public Usage {
      reports = reports == null ? List.of() : reports;
    }
  }

  /** A request that keeps no delivery history. */
  public ContextRequest(String query, Integer tokenBudget, String asOf, String knownAsOf,
                        List<String> includeSources, List<String> excludeSources) {
    this(query, tokenBudget, asOf, knownAsOf, includeSources, excludeSources, null, null, null, null, null, null, null, null, null, null);
  }

  public ContextRequest {
    if (tokenBudget == null) tokenBudget = DEFAULT_BUDGET;
  }

  /** Whether to repeat evidence the window already received. */
  public enum Delivery {
    ALL, UNSEEN;

    @JsonCreator
    public static Delivery fromWire(String value) {
      return switch (value) {
        case "all" -> ALL;
        case "unseen" -> UNSEEN;
        default -> throw new IllegalArgumentException("delivery must be all or unseen");
      };
    }

    @JsonValue
    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** All retrieval constraints are inherited from the original request. */
  public record Expand(@NotBlank String handle,
                       @JsonDeserialize(using = Budget.class) @Min(1) @Max(MAX_BUDGET) Integer tokenBudget) {
    public Expand {
      if (tokenBudget == null) tokenBudget = DEFAULT_BUDGET;
    }
  }

  /** Jackson otherwise truncates fractional JSON numbers before bean validation sees them. */
  public static final class Budget extends ValueDeserializer<Integer> {
    @Override
    public Integer deserialize(JsonParser parser, DeserializationContext context) {
      if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
        return context.reportInputMismatch(Integer.class, "tokenBudget must be an integer");
      }
      return parser.getIntValue();
    }
  }
}
