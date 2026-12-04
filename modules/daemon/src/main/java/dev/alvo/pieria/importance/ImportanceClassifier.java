package dev.alvo.pieria.importance;

import java.util.List;

/**
 * Judges the importance of a batch of memories. The answer is either empty, meaning no answer: the
 * call failed (a timeout, a refused or unreachable model), which says nothing about the memories; or
 * aligned 1:1 with {@code items}, with {@code null} for each item the classifier could not judge.
 */
public interface ImportanceClassifier {

  List<ModelJudgement> classify(List<String> priorities, List<AssessmentItem> items);

  /** A short stable name stored with each assessment. */
  String name();

  /** The model that does the judging, stored with each assessment; may be null. */
  String model();
}
