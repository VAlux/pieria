package dev.alvo.pieria.sleep;

import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryTimes;
import dev.alvo.pieria.domain.temporal.ConflictDecision;
import dev.alvo.pieria.ingestion.ConflictJudge;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * The contradiction half of sleep: asks the model whether a memory that has just slept contradicts
 * an older stored fact, and applies the grounded answers to memories that are already stored.
 *
 * <p>A memory is only ever compared with statements made strictly before it, so the memory being
 * slept is always the newer side and the older fact is the one replaced or corrected. Candidates
 * come only from {@link MemoryStore#conflictCandidates}, which is scoped to the memory's origin: a
 * harvested memory never meets another source's facts, and the user's own memories never meet
 * harvested ones. Model calls fan out on virtual threads; every store write stays on the calling
 * thread, in chunk order.
 */
@Component
public class ContradictionStage {
  private static final Logger log = LoggerFactory.getLogger(ContradictionStage.class);
  private static final String PHASE = "contradictions";
  private static final int CANDIDATE_LIMIT = 12;

  private final MemoryStore store;
  private final ModelGateway model;
  private final SleepProperties global;

  public ContradictionStage(MemoryStore store, ModelGateway model, SleepProperties global) {
    this.store = store;
    this.model = model;
    this.global = global;
  }

  /**
   * Check every eligible memory of {@code chunk}. A model failure for one memory counts it as checked
   * with no change; it is not retried. Ticks {@code lane} per memory, which is where a cancelled
   * sleep stops.
   */
  public SleepResult.Contradictions check(String profileId, List<Memory> chunk, IngestProgressListener lane) {
    List<Memory> eligible = chunk.stream().filter(ConflictJudge::eligible).toList();
    lane.onPhase(PHASE, 0, eligible.size());
    if (eligible.isEmpty()) {
      return SleepResult.Contradictions.NONE;
    }
    Semaphore gate = new Semaphore(global.parallelism());
    List<Pending> pending = new ArrayList<>(eligible.size());
    ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
    try {
      for (Memory memory : eligible) {
        List<RevisionResponse> candidates = olderCandidates(profileId, memory);
        pending.add(new Pending(memory, candidates, candidates.isEmpty() ? null
          : exec.submit(() -> classify(gate, memory, candidates))));
      }
      int replaced = 0;
      int corrected = 0;
      int done = 0;
      for (Pending item : pending) {
        ConflictDecision decision = item.decision();
        if (decision != null && store.applyConflict(profileId, item.memory.id(), decision)) {
          if ("replacement".equals(decision.relationship())) {
            replaced++;
          } else {
            corrected++;
          }
        }
        lane.onPhase(PHASE, ++done, eligible.size());
      }
      return new SleepResult.Contradictions(eligible.size(), replaced, corrected);
    } finally {
      exec.shutdownNow();
    }
  }

  /**
   * The stored revisions {@code memory} may contradict: not itself, not already in its own fact
   * group, and stated strictly before it.
   */
  private List<RevisionResponse> olderCandidates(String profileId, Memory memory) {
    Set<String> ownGroups = new HashSet<>();
    for (RevisionResponse own : store.revisions(profileId, memory.id())) {
      ownGroups.add(own.factGroup());
    }
    Instant knowledgeTime = MemoryTimes.knowledgeTime(memory);
    return store.conflictCandidates(profileId, memory, CANDIDATE_LIMIT).stream()
      .filter(c -> !c.memoryId().equals(memory.id()) && !ownGroups.contains(c.factGroup()))
      .filter(c -> {
        Instant stated = c.statedAt() != null ? c.statedAt() : c.validFrom();
        return stated != null && stated.isBefore(knowledgeTime);
      })
      .toList();
  }

  private List<ConflictDecision> classify(Semaphore gate, Memory memory, List<RevisionResponse> candidates)
    throws InterruptedException {
    gate.acquire();
    try {
      return model.classifyConflicts(memory.content(), candidates);
    } finally {
      gate.release();
    }
  }

  private record Pending(Memory memory, List<RevisionResponse> candidates, Future<List<ConflictDecision>> call) {
    /** The one grounded decision for this memory, or null when there is none or the model failed. */
    ConflictDecision decision() {
      if (call == null) {
        return null;
      }
      try {
        return ConflictJudge.accept(memory.content(), candidates, call.get()).orElse(null);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new TaskCancelledException();
      } catch (ExecutionException e) {
        log.warn("contradiction check failed for memory {}: {}", memory.id(), e.getCause().toString());
        return null;
      }
    }
  }
}
