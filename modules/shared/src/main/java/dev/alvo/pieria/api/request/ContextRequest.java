package dev.alvo.pieria.api.request;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import dev.alvo.pieria.api.response.MemoryOrigin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.List;
import java.util.Locale;

/**
 * A bounded evidence request. The token budget applies to the complete rendered text.
 *
 * @param delivery   {@code unseen} leaves out what this context window already received; null means {@code all}
 * @param sessionId  the caller's session, required with {@code unseen}
 * @param generation the caller's id for the current context window, required with {@code unseen}. It must change
 *                   whenever the window loses text, as on compaction
 * @param worktree   an opaque id of the checkout the caller works in, if it knows one
 * @param subagent   the subagent asking, if it is one
 */
public record ContextRequest(
  @NotBlank String query,
  @JsonDeserialize(using = Budget.class) @Min(1) @Max(MAX_BUDGET) Integer tokenBudget,
  String asOf,
  String knownAsOf,
  List<@NotBlank @Pattern(regexp = MemoryOrigin.SOURCE_ID_REGEX) String> includeSources,
  List<@NotBlank @Pattern(regexp = MemoryOrigin.SOURCE_ID_REGEX) String> excludeSources,
  Delivery delivery,
  @Size(max = MAX_ID) String sessionId,
  @Size(max = MAX_ID) String generation,
  @Size(max = MAX_ID) String worktree,
  @Size(max = MAX_ID) String subagent) {

  public static final int DEFAULT_BUDGET = 1500;
  public static final int MAX_BUDGET = 16384;
  private static final int MAX_ID = 256;

  /** A request that keeps no delivery history. */
  public ContextRequest(String query, Integer tokenBudget, String asOf, String knownAsOf,
                        List<String> includeSources, List<String> excludeSources) {
    this(query, tokenBudget, asOf, knownAsOf, includeSources, excludeSources, null, null, null, null, null);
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
