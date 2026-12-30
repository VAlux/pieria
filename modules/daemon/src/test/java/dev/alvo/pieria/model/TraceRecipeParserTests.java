package dev.alvo.pieria.model;

import dev.alvo.pieria.ingestion.trace.TraceRecipe;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TraceRecipeParserTests {
  @Test
  void readsRecipesWithAndWithoutEvidence() {
    assertThat(OpenAiModelGateway.parseTraceRecipes("""
      ```json
      [{"command":"make","statement":"A.","evidence":[1,3]},{"command":"make","statement":"B."},{"statement":"no command"}]
      ```""")).containsExactly(new TraceRecipe("make", "A.", List.of(1, 3)), new TraceRecipe("make", "B."));
    assertThat(OpenAiModelGateway.parseTraceRecipes("nothing durable")).isEmpty();
  }

  @Test
  void malformedEvidenceNeverPassesForNone() {
    assertThat(OpenAiModelGateway.parseTraceRecipes("""
      [{"command":"a","statement":"A.","evidence":"1 and 3"},{"command":"b","statement":"B.","evidence":["x",2]}]"""))
      .extracting(TraceRecipe::evidence).containsExactly(List.of(0), List.of(0, 2));
  }
}
