package dev.alvo.pieria.importance;

import dev.alvo.pieria.model.ModelGateway;
import org.springframework.stereotype.Component;

import java.util.List;

/** Judges importance with the configured small (extraction) model, on this machine's provider. */
@Component
public class LocalImportanceClassifier implements ImportanceClassifier {

  private final ModelGateway modelGateway;

  public LocalImportanceClassifier(ModelGateway modelGateway) {
    this.modelGateway = modelGateway;
  }

  @Override
  public List<ModelJudgement> classify(List<String> priorities, List<AssessmentItem> items) {
    return modelGateway.assessImportance(priorities, items);
  }

  @Override
  public String name() {
    return "local";
  }

  @Override
  public String model() {
    return modelGateway.extractionModelName();
  }
}
