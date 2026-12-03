package dev.alvo.pieria.importance;

import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.model.FakeModelGateway;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LocalImportanceClassifierTests {

  private final FakeModelGateway gateway = new FakeModelGateway();
  private final LocalImportanceClassifier classifier = new LocalImportanceClassifier(gateway);

  @Test
  void identifiesItselfAndTheExtractionModel() {
    assertThat(classifier.name()).isEqualTo("local");
    assertThat(classifier.model()).isEqualTo(gateway.extractionModelName()).isEqualTo("fake-small");
  }

  @Test
  void delegatesToTheGatewayAndKeepsAlignment() {
    gateway.setImportanceJudge(item -> item.content().startsWith("tax")
      ? new ModelJudgement(Importance.HIGH, AnchorKind.DEADLINE, "Friday", "tax")
      : null);
    var items = List.of(new AssessmentItem("fact", "tax due Friday", null, null),
      new AssessmentItem("fact", "weather", null, null));

    var out = classifier.classify(List.of("money"), items);

    assertThat(out).hasSize(2);
    assertThat(out.get(0).importance()).isEqualTo(Importance.HIGH);
    assertThat(out.get(1)).isNull();
    assertThat(gateway.assessBatchSizes()).containsExactly(2);
  }

  @Test
  void passesAScriptedBatchReplyThrough() {
    var reply = Arrays.asList(new ModelJudgement(Importance.LOW, AnchorKind.NONE, "", "x"), null);
    gateway.setImportanceReply(reply);

    var out = classifier.classify(List.of(), List.of(
      new AssessmentItem("fact", "a", null, null), new AssessmentItem("fact", "b", null, null)));

    assertThat(out).isEqualTo(reply);
  }

  @Test
  void anUnscriptedFakeJudgesEveryItemNormal() {
    var out = classifier.classify(List.of(), List.of(new AssessmentItem("fact", "a", null, null)));

    assertThat(out).containsExactly(new ModelJudgement(Importance.NORMAL, AnchorKind.NONE, "", "fake"));
  }
}
