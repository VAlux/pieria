package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.usage.UsageService;
import dev.alvo.pieria.importance.AttentionService;
import dev.alvo.pieria.api.conversion.MemoryResponseConverter;
import dev.alvo.pieria.api.request.RecallRequest;
import dev.alvo.pieria.api.response.MemoryResponse;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.sleep.SleepStamp;
import dev.alvo.pieria.ingestion.IngestionService;
import dev.alvo.pieria.ingestion.trace.TraceIngestionService;
import dev.alvo.pieria.ingestion.transcript.TranscriptParserRegistry;
import dev.alvo.pieria.profile.ProfileService;
import dev.alvo.pieria.profile.ProfileStatsService;
import dev.alvo.pieria.retrieval.RecallResult;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.task.TaskRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.core.convert.converter.Converter;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Recall responses carry the sleep stamps {@link ProfileService#recallSleepStamps} looks up for the
 * recalled memories; which profile each stamp is read from is the service's concern.
 */
class ProfileControllerRecallSleepTests {
  private static final Instant SLEPT = Instant.parse("2026-11-30T03:12:00Z");

  private final RetrievalService retrieval = mock(RetrievalService.class);
  private final ProfileService profiles = mock(ProfileService.class);

  private static Memory memory(String content) {
    return new Memory("id-" + content, "s", MemoryType.FACT, content, null, null, false, "{}", null, SLEPT);
  }

  private List<RecallCandidate> recalls(RecallCandidate... candidates) {
    when(retrieval.recall(anyString(), anyString(), anyInt(), anyBoolean(), any(), anyBoolean(), any(), any(), any()))
      .thenReturn(new RecallResult("answer", List.of(candidates), List.of(), List.of(), null));
    return List.of(candidates);
  }

  private List<MemoryResponse> recall(String profile) {
    TaskRegistry tasks = new TaskRegistry();
    try {
      @SuppressWarnings("unchecked")
      ProfileController controller = new ProfileController(mock(IngestionService.class),
        mock(TraceIngestionService.class), retrieval, profiles, mock(ProfileStatsService.class),
        JsonMapper.builder().build(), tasks, new MemoryResponseConverter(), mock(Converter.class),
        new TranscriptParserRegistry(List.of()), mock(AttentionService.class), mock(UsageService.class));
      return controller.recall(profile, new RecallRequest("anything", null, null, null, null, null, null, null)).memories();
    } finally {
      tasks.shutdown();
    }
  }

  @Test
  void recalledMemoriesCarryTheStampsTheServiceFindsForThem() {
    Memory own = memory("own fact");
    Memory childs = memory("child fact");
    Memory fresh = memory("fresh fact");
    List<RecallCandidate> candidates = recalls(new RecallCandidate(own, 1, "rrf:fts", "parent"),
      new RecallCandidate(childs, 1, "rrf:fts", "child"), new RecallCandidate(fresh, 1, "rrf:fts", "parent"));
    when(profiles.recallSleepStamps("parent", candidates)).thenReturn(Map.of(
      own.id(), new SleepStamp(SLEPT, "run-p"), childs.id(), new SleepStamp(SLEPT, "run-c")));

    List<MemoryResponse> memories = recall("parent");

    assertThat(memories).extracting(MemoryResponse::sleepRunId).containsExactly("run-p", "run-c", null);
    assertThat(memories).extracting(MemoryResponse::sleptAt).containsExactly(SLEPT, SLEPT, null);
    assertThat(memories).extracting(MemoryResponse::profile).containsExactly("parent", "child", "parent");
    verify(profiles, times(1)).recallSleepStamps("parent", candidates);
  }
}
