package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.importance.AttentionChange;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AttentionChangeParserTests {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private static AttentionChange parse(String json) {
    return AttentionChangeParser.parse(MAPPER.readTree(json));
  }

  private static void rejects(String json) {
    assertThatThrownBy(() -> parse(json)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void nullClearsAbsentLeaves() {
    AttentionChange cleared = parse("{\"importance\":null,\"anchor\":null}");
    assertThat(cleared.importance().present()).isTrue();
    assertThat(cleared.importance().value()).isNull();
    assertThat(cleared.anchor().present()).isTrue();
    assertThat(cleared.anchor().value()).isNull();

    AttentionChange untouched = parse("{}");
    assertThat(untouched.importance().present()).isFalse();
    assertThat(untouched.anchor().present()).isFalse();
    assertThat(untouched.pinned()).isNull();
    assertThat(untouched.dismissed()).isNull();
  }

  @Test
  void importanceTakesAWireValue() {
    assertThat(parse("{\"importance\":\"low\"}").importance().value()).isEqualTo(Importance.LOW);
    rejects("{\"importance\":\"urgent\"}");
    rejects("{\"importance\":3}");
  }

  @Test
  void anchorForms() {
    var none = parse("{\"anchor\":{\"kind\":\"none\"}}").anchor().value();
    assertThat(none.kind()).isEqualTo(AnchorKind.NONE);
    assertThat(none.value()).isNull();

    var day = parse("{\"anchor\":{\"kind\":\"deadline\",\"value\":\"2026-12-10\"}}").anchor().value();
    assertThat(day.kind()).isEqualTo(AnchorKind.DEADLINE);
    assertThat(day.value()).isEqualTo("2026-12-10");
    assertThat(day.precision()).isEqualTo(AnchorPrecision.DAY);

    var moment = parse("{\"anchor\":{\"kind\":\"scheduled\",\"value\":\"2026-12-10T09:30:00+02:00\"}}").anchor().value();
    assertThat(moment.kind()).isEqualTo(AnchorKind.SCHEDULED);
    assertThat(moment.value()).isEqualTo("2026-12-10T09:30:00+02:00");
    assertThat(moment.precision()).isEqualTo(AnchorPrecision.DATETIME);

    rejects("{\"anchor\":{\"kind\":\"deadline\",\"value\":\"next week\"}}");
    rejects("{\"anchor\":{\"kind\":\"deadline\"}}");
    rejects("{\"anchor\":{\"kind\":\"scheduled\",\"value\":\"2026-12-10T09:30:00\"}}");
    rejects("{\"anchor\":{\"kind\":\"none\",\"value\":\"2026-12-10\"}}");
    rejects("{\"anchor\":{\"value\":\"2026-12-10\"}}");
    rejects("{\"anchor\":{\"kind\":\"soon\",\"value\":\"2026-12-10\"}}");
    rejects("{\"anchor\":\"2026-12-10\"}");
    rejects("{\"anchor\":{\"kind\":\"deadline\",\"value\":\"2026-12-10\",\"extra\":1}}");
  }

  @Test
  void flagsAreBooleans() {
    AttentionChange change = parse("{\"pinned\":true,\"dismissed\":false}");
    assertThat(change.pinned()).isTrue();
    assertThat(change.dismissed()).isFalse();
    rejects("{\"pinned\":\"yes\"}");
    rejects("{\"dismissed\":null}");
    rejects("{\"pinned\":1}");
  }

  @Test
  void unknownFieldIsRejected() {
    rejects("{\"priority\":\"high\"}");
    rejects("{\"pinned\":true,\"colour\":\"red\"}");
  }

  @Test
  void aBodyThatIsNotAnObjectIsRejected() {
    rejects("[]");
    rejects("\"pinned\"");
    JsonNode missing = null;
    assertThatThrownBy(() -> AttentionChangeParser.parse(missing)).isInstanceOf(IllegalArgumentException.class);
  }
}
