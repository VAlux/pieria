package dev.alvo.pieria.api.request;

import dev.alvo.pieria.api.response.MemoryOrigin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.List;

/** A bounded evidence request. The token budget applies to the complete rendered text. */
public record ContextRequest(
  @NotBlank String query,
  @JsonDeserialize(using = Budget.class) @Min(1) @Max(MAX_BUDGET) Integer tokenBudget,
  String asOf,
  String knownAsOf,
  List<@NotBlank @Pattern(regexp = MemoryOrigin.SOURCE_ID_REGEX) String> includeSources,
  List<@NotBlank @Pattern(regexp = MemoryOrigin.SOURCE_ID_REGEX) String> excludeSources) {

  public static final int DEFAULT_BUDGET = 1500;
  public static final int MAX_BUDGET = 16384;

  public ContextRequest {
    if (tokenBudget == null) tokenBudget = DEFAULT_BUDGET;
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
