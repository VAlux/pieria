package dev.alvo.pieria.importance;

import dev.alvo.pieria.config.ImportanceProperties;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.AssessmentQueueEntry;
import dev.alvo.pieria.domain.importance.RuleAssessments;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.slots.ModelRoleOverride;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.usage.InferenceUsageAccumulator;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import dev.alvo.pieria.storage.MemoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Judges the memories waiting in the assessment queue. Rule-only kinds that still arrive through the
 * queue (the backfill) get a rule row without a model call; the rest go to the classifier, one call
 * per space, with a single-memory retry for each line the batch left unanswered. A failed call (an
 * empty reply) ends the tick and charges no attempt. Every store write happens on the calling thread.
 */
@Component
public class AssessmentWorker {

  private static final Logger log = LoggerFactory.getLogger(AssessmentWorker.class);

  /** How many pages without model work one tick clears before it yields. */
  static final int MAX_PAGES_PER_TICK = 50;

  /** A queued memory that needs the model, with the space that owns it. */
  private record Pending(AssessmentQueueEntry entry, Memory memory, String profileId) {
  }

  private final MemoryStore store;
  private final ImportanceClassifier classifier;
  private final ModelGateway modelGateway;
  private final PrioritiesChain priorities;
  private final ImportanceProperties properties;

  public AssessmentWorker(MemoryStore store, ImportanceClassifier classifier, ModelGateway modelGateway,
                          PrioritiesChain priorities, ImportanceProperties properties) {
    this.store = store;
    this.classifier = classifier;
    this.modelGateway = modelGateway;
    this.priorities = priorities;
    this.properties = properties;
  }

  /**
   * Handles one batch of the queue; returns how many assessments were written. A page that holds no
   * model work (only rule-only and dropped rows) is cleared and the next page is read in the same
   * tick, up to {@link #MAX_PAGES_PER_TICK}, so a backlog of rule-only rows does not hold up the
   * memories behind it. A page with model work ends the tick.
   */
  public int drainOnce() {
    int written = 0;
    for (int page = 0; page < MAX_PAGES_PER_TICK; page++) {
      List<AssessmentQueueEntry> entries = store.drainAssessmentQueue(properties.batchSize());
      if (entries.isEmpty()) {
        return written;
      }
      Instant now = Instant.now();
      List<Pending> modelWork = new ArrayList<>();
      for (Pending pending : livePending(entries)) {
        if (RuleAssessments.ruleOnly(pending.memory())) {
          store.saveAssessment(RuleAssessments.ruleAssessment(pending.memory(), pending.profileId(), now));
          written++;
        } else {
          modelWork.add(pending);
        }
      }
      if (!modelWork.isEmpty()) {
        return written + assessWithModel(modelWork, now);
      }
    }
    return written;
  }

  /** Rows that need the same space and the same member of the small slot form one batch. */
  private record BatchKey(String profileId, SlotRole use) {
  }

  private int assessWithModel(List<Pending> modelWork, Instant now) {
    Map<BatchKey, List<Pending>> batches = new LinkedHashMap<>();
    for (Pending pending : modelWork) {
      SlotRole use = pending.entry().use();
      batches.computeIfAbsent(new BatchKey(pending.profileId(), use), _ -> new ArrayList<>()).add(pending);
    }
    boolean slotUsable = modelGateway.isExtractionModelUsable();
    int written = 0;
    boolean slotFailed = false;
    for (Map.Entry<BatchKey, List<Pending>> batch : batches.entrySet()) {
      SlotRole use = batch.getKey().use();
      if (use == null && (slotFailed || !slotUsable)) {
        // Rows that leave the choice to the slot wait together; a forced row still goes to its member.
        log.debug("importance assessment waiting: extraction model is not usable or gave no answer, {} memories stay queued",
          batch.getValue().size());
        continue;
      }
      SpaceOutcome outcome = assessSpace(batch.getKey().profileId(), batch.getValue(), use, now);
      written += outcome.written();
      if (outcome.callFailed() && use == null) {
        // A failed call (often a timeout) would fail again for every row behind it, each costing a
        // full timeout on the shared scheduler thread; leave the rest queued for the next tick.
        log.warn("importance assessment model call gave no answer; the remaining memories stay queued for the next pass");
        slotFailed = true;
      }
    }
    return written;
  }

  /**
   * The entries still worth assessing. A row whose memory is gone or forgotten, or that has failed
   * too often, is taken off the queue here.
   */
  private List<Pending> livePending(List<AssessmentQueueEntry> entries) {
    Map<String, String> ownerNames = store.memoryOwnerNames(entries.stream().map(AssessmentQueueEntry::memoryId).toList());
    Map<String, String> profileIds = new HashMap<>();
    List<Pending> live = new ArrayList<>();
    for (AssessmentQueueEntry entry : entries) {
      if (entry.attempts() >= properties.maxAttempts()) {
        log.error("importance assessment given up on memory {} after {} failed attempts", entry.memoryId(),
          entry.attempts());
        store.dropAssessmentQueueRow(entry.memoryId());
        continue;
      }
      Memory memory = store.findMemoryById(entry.memoryId()).orElse(null);
      String owner = ownerNames.get(entry.memoryId());
      String profileId = owner == null ? null
        : profileIds.computeIfAbsent(owner, name -> store.findProfile(name).map(Profile::id).orElse(null));
      if (memory == null || profileId == null) {
        log.debug("importance assessment dropped queue row of gone or forgotten memory {}", entry.memoryId());
        store.dropAssessmentQueueRow(entry.memoryId());
        continue;
      }
      live.add(new Pending(entry, memory, profileId));
    }
    return live;
  }

  /**
   * One space's batch. An empty (or null) reply is a failed call: no attempt is charged and nothing
   * is retried. A reply of the wrong size, and each line it left unanswered, is retried one memory at
   * a time; a retry that fails the same way stops further calls and leaves its memory queued, while a
   * retry that answers nothing usable charges the memory an attempt. A batch forced to one member is
   * different: a failed call charges every memory it covers an attempt, so those rows end failed
   * after {@code maxAttempts} instead of standing at the head of the queue.
   */
  private SpaceOutcome assessSpace(String profileId, List<Pending> space, SlotRole forced, Instant now) {
    List<String> chain = priorities.forProfile(profileId);
    String hash = PrioritiesChain.hash(chain);
    List<AssessmentItem> items = space.stream().map(AssessmentWorker::item).toList();

    Answer batch = classify(chain, items, forced);
    List<ModelJudgement> reply = batch.judgements();
    if (noAnswer(reply)) {
      if (forced != null) {
        space.forEach(pending -> store.recordAssessmentFailure(pending.memory().id()));
      }
      return new SpaceOutcome(0, true);
    }
    boolean aligned = reply.size() == items.size();
    boolean callFailed = false;
    int written = 0;
    for (int i = 0; i < space.size(); i++) {
      Memory memory = space.get(i).memory();
      ModelJudgement judgement = aligned ? reply.get(i) : null;
      ServedBy servedBy = batch.servedBy();
      if (judgement == null) {
        if (callFailed) {
          if (forced != null) {
            store.recordAssessmentFailure(memory.id());
          }
          continue; // a call has failed this tick: leave the memory queued, uncharged unless forced
        }
        Answer retry = classify(chain, List.of(items.get(i)), forced);
        List<ModelJudgement> one = retry.judgements();
        if (noAnswer(one)) {
          callFailed = true;
          if (forced != null) {
            store.recordAssessmentFailure(memory.id());
          }
          continue;
        }
        judgement = one.size() == 1 ? one.getFirst() : null;
        servedBy = retry.servedBy();
      }
      if (judgement == null) {
        store.recordAssessmentFailure(memory.id());
        continue;
      }
      store.saveAssessment(new Assessment(memory.id(), profileId, judgement.importance(),
        AnchorResolver.resolve(judgement, memory, AssessmentRules.statedOn(memory), now), judgement.reason(),
        classifier.name(), servedBy == null ? null : servedBy.model(),
        servedBy == null ? null : servedBy.role().wire(), servedBy == null ? null : servedBy.providerName(),
        hash, now));
      written++;
    }
    return new SpaceOutcome(written, callFailed);
  }

  /** What one classifier call answered and the member that answered it; null when none reported. */
  private record Answer(List<ModelJudgement> judgements, ServedBy servedBy) {
  }

  /**
   * One classifier call. A forced role binds around this call alone, which is the small slot's, and
   * the member that served it is read back from the call's own accumulator.
   */
  private Answer classify(List<String> chain, List<AssessmentItem> items, SlotRole forced) {
    InferenceUsageAccumulator usage = new InferenceUsageAccumulator();
    List<ModelJudgement> reply;
    try (var ignored = InferenceUsageSink.bind(usage);
         var role = forced == null ? null : ModelRoleOverride.force(forced)) {
      reply = classifier.classify(chain, items);
    }
    ServedBy servedBy = usage.servedBy(Slot.SMALL).stream().reduce((first, second) -> second).orElse(null);
    return new Answer(reply, servedBy);
  }

  /** An empty or null reply: the call failed, so it says nothing about the memories asked about. */
  private static boolean noAnswer(List<ModelJudgement> reply) {
    return reply == null || reply.isEmpty();
  }

  /** What one space's batch wrote, and whether a model call failed so the tick should end. */
  private record SpaceOutcome(int written, boolean callFailed) {
  }

  private static AssessmentItem item(Pending pending) {
    Memory memory = pending.memory();
    String label = MemoryOrigins.parse(memory.payload()).map(origin -> origin.renderLabel()).orElse(null);
    return new AssessmentItem(memory.type().wire(), memory.content(), AssessmentRules.statedOn(memory), label);
  }
}
