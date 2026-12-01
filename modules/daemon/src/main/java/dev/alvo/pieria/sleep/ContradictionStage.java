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
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
   * with no change; it is not retried. A {@link ModelUnavailableException} is different: it ends the
   * stage, unwrapped, before any decision of the chunk is applied. Because the production gateway
   * answers an outage (or a model it does not serve) with "no conflicts", the extraction model's
   * usability ({@link ModelGateway#isExtractionModelUsable()}) is checked before the chunk's model
   * calls and again after their answers are in, whenever any call was made. Ticks {@code lane} per
   * memory, which is where a cancelled sleep stops.
   */
  public SleepResult.Contradictions check(String profileId, List<Memory> chunk, IngestProgressListener lane) {
    List<Memory> eligible = chunk.stream().filter(ConflictJudge::eligible).toList();
    lane.onPhase(PHASE, 0, eligible.size());
    if (eligible.isEmpty()) {
      return SleepResult.Contradictions.NONE;
    }
    Map<Memory, List<RevisionResponse>> compared = new LinkedHashMap<>();
    for (Memory memory : eligible) {
      compared.put(memory, olderCandidates(profileId, memory));
    }
    boolean modelNeeded = compared.values().stream().anyMatch(candidates -> !candidates.isEmpty());
    if (modelNeeded) {
      requireModelUsable("model provider unreachable or extraction model unavailable; skipping contradiction checks");
    }
    Semaphore gate = new Semaphore(global.parallelism());
    List<Pending> pending = new ArrayList<>(eligible.size());
    ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
    try {
      compared.forEach((memory, candidates) -> pending.add(new Pending(memory, candidates,
        candidates.isEmpty() ? null : exec.submit(() -> classify(gate, memory, candidates)))));
      // Every model answer is in before anything is written, so an outage leaves the chunk untouched.
      List<ConflictDecision> decisions = new ArrayList<>(pending.size());
      for (Pending item : pending) {
        decisions.add(item.decision());
        lane.onPhase(PHASE, decisions.size(), eligible.size());
      }
      if (modelNeeded) {
        // The gateway turns an outage into "no conflicts", so only the provider itself can tell the two apart.
        requireModelUsable("model provider or extraction model lost during contradiction checks; nothing applied");
      }
      int replaced = 0;
      int corrected = 0;
      for (int i = 0; i < pending.size(); i++) {
        ConflictDecision decision = decisions.get(i);
        if (decision != null && store.applyConflict(profileId, pending.get(i).memory.id(), decision)) {
          if ("replacement".equals(decision.relationship())) {
            replaced++;
          } else {
            corrected++;
          }
        }
      }
      return new SleepResult.Contradictions(eligible.size(), replaced, corrected);
    } finally {
      // Also cancels calls still queued or running when one memory's outage ends the stage.
      exec.shutdownNow();
    }
  }

  /** The provider answering is not enough: it must still serve the extraction model the checks call. */
  private void requireModelUsable(String message) {
    if (!model.isExtractionModelUsable()) {
      throw new ModelUnavailableException(message);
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
    /**
     * The one grounded decision for this memory, or null when there is none or the model failed.
     * A provider outage is not a failed comparison: it propagates, so the chunk is not stamped.
     */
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
        if (e.getCause() instanceof ModelUnavailableException outage) {
          throw outage;
        }
        log.warn("contradiction check failed for memory {}: {}", memory.id(), e.getCause().toString());
        return null;
      }
    }
  }
}
