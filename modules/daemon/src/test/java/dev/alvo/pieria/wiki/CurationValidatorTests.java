package dev.alvo.pieria.wiki;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.wiki.WikiData.Decision;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CurationValidatorTests {
  private static final Set<String> BATCH = Set.of("a", "b", "c", "d");
  private static final Set<String> KNOWN = Set.of("a", "b", "c", "d", "k1");

  private static String reply(String... entries) {
    return "{\"decisions\":[" + String.join(",", entries) + "]}";
  }

  @Test void keepsValidDecisionsOfEveryAction() {
    List<Decision> out = CurationValidator.parse(reply(
      "{\"id\":\"a\",\"action\":\"topic\",\"title\":\"Alpha\",\"reason\":\"r\"}",
      "{\"id\":\"b\",\"action\":\"merge\",\"into\":\"a\"}",
      "{\"id\":\"c\",\"action\":\"child\",\"into\":\"k1\",\"title\":\"C part\"}",
      "{\"id\":\"d\",\"action\":\"drop\",\"reason\":\"generic\"}"), BATCH, KNOWN);

    assertThat(out).extracting(Decision::subjectId).containsExactly("a", "b", "c", "d");
    assertThat(out).extracting(Decision::action).containsExactly("topic", "merge", "child", "drop");
    assertThat(out.get(0).title()).isEqualTo("Alpha");
    assertThat(out.get(1).intoId()).isEqualTo("a");
    assertThat(out.get(2).intoId()).isEqualTo("k1");
    assertThat(out.get(3).reason()).isEqualTo("generic");
  }

  @Test void reasonsAreStrippedKeptOnOneLineAndCappedAt300() {
    List<Decision> out = CurationValidator.parse(reply(
      "{\"id\":\"a\",\"action\":\"topic\",\"reason\":\"  first line\\nsecond\\r\\n\\nthird  \"}",
      "{\"id\":\"b\",\"action\":\"drop\",\"reason\":\"" + "x".repeat(400) + "\"}",
      "{\"id\":\"c\",\"action\":\"drop\",\"reason\":\" \\n \"}"), BATCH, KNOWN);

    assertThat(out.get(0).reason()).isEqualTo("first line second third");
    assertThat(out.get(1).reason()).hasSize(300);
    assertThat(out.get(2).reason()).isNull();
  }

  @Test void dropsUnknownIdsActionsAndBadTargets() {
    List<Decision> out = CurationValidator.parse(reply(
      "{\"id\":\"zzz\",\"action\":\"topic\"}",
      "{\"id\":\"a\",\"action\":\"explode\"}",
      "{\"id\":\"b\",\"action\":\"merge\"}",
      "{\"id\":\"c\",\"action\":\"child\",\"into\":\"nope\"}",
      "{\"id\":\"d\",\"action\":\"merge\",\"into\":\"d\"}",
      "{\"id\":\"a\",\"action\":\"topic\"}",
      "{\"id\":\"b\",\"action\":\"topic\"}"), BATCH, KNOWN);

    assertThat(out).extracting(Decision::subjectId).containsExactly("a", "b");
    assertThat(out).extracting(Decision::action).containsOnly("topic");
  }

  @Test void clearsAnOverlongOrMultilineTitleButKeepsTheDecision() {
    List<Decision> out = CurationValidator.parse(reply(
      "{\"id\":\"a\",\"action\":\"topic\",\"title\":\"" + "x".repeat(81) + "\"}",
      "{\"id\":\"b\",\"action\":\"topic\",\"title\":\"two\\nlines\"}",
      "{\"id\":\"c\",\"action\":\"topic\",\"title\":\"" + "y".repeat(80) + "\"}"), BATCH, KNOWN);

    assertThat(out).hasSize(3);
    assertThat(out.get(0).title()).isNull();
    assertThat(out.get(1).title()).isNull();
    assertThat(out.get(2).title()).hasSize(80);
  }

  @Test void firstDecisionPerIdWins() {
    List<Decision> out = CurationValidator.parse(reply(
      "{\"id\":\"a\",\"action\":\"drop\"}", "{\"id\":\"a\",\"action\":\"topic\"}",
      "{\"id\":\"b\",\"action\":\"topic\"}"), BATCH, KNOWN);

    assertThat(out).hasSize(2);
    assertThat(out.get(0).action()).isEqualTo("drop");
  }

  @Test void aReplyDecidingUnderHalfTheBatchFails() {
    Set<String> ids = new LinkedHashSet<>();
    String[] entries = new String[19];
    for (int i = 0; i < 40; i++) {
      ids.add("s" + i);
    }
    for (int i = 0; i < 19; i++) {
      entries[i] = "{\"id\":\"s" + i + "\",\"action\":\"topic\"}";
    }

    assertThatThrownBy(() -> CurationValidator.parse(reply(entries), ids, ids))
      .isInstanceOfSatisfying(WikiException.class, e -> {
        assertThat(e.status()).isEqualTo(502);
        assertThat(e.getMessage()).isEqualTo("invalid_curation");
      });
  }

  @Test void aReplyThatDoesNotParseFails() {
    for (String raw : new String[] {null, "", "no json here", "{\"decisions\":", "{\"other\":[]}"}) {
      assertThatThrownBy(() -> CurationValidator.parse(raw, BATCH, KNOWN))
        .isInstanceOfSatisfying(WikiException.class, e -> assertThat(e.getMessage()).isEqualTo("invalid_curation"));
    }
  }

  @Test void stripsACodeFenceAroundTheReply() {
    String raw = "```json\n" + reply("{\"id\":\"a\",\"action\":\"topic\"}", "{\"id\":\"b\",\"action\":\"topic\"}")
      + "\n```";
    assertThat(CurationValidator.parse(raw, BATCH, KNOWN)).hasSize(2);
  }
}
