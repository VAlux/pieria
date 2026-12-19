package dev.alvo.pieria.wiki;

import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.usage.InferenceUsageAccumulator;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.Hash;
import dev.alvo.pieria.tools.Tokens;
import dev.alvo.pieria.wiki.WikiData.Decision;
import dev.alvo.pieria.wiki.WikiData.Hint;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Asks the model which wiki candidates become topics, only for those whose evidence moved since they were
 * decided, and keeps the answers.
 */
@Service
public class TopicCurator {
  private static final Logger LOG = LoggerFactory.getLogger(TopicCurator.class);
  private static final double GROWTH = 1.5;
  private static final int MAX_KEPT = 150;
  /** The validator's error for a reply that does not parse or decides too little. */
  private static final String INVALID = "invalid_curation";
  private static final String INVALID_STOP = "invalid-curation";
  private static final String MODEL_UNAVAILABLE = "model-unavailable";
  private static final String WOKE = "woke";
  private static final Comparator<Subject> BY_PRIOR =
    Comparator.comparingDouble(Subject::prior).reversed().thenComparing(Subject::id);

  /**
   * {@code asked} is the number of distinct candidates sent to the model for a decision this run, counted when the
   * call is made, so a call that fails or times out still counts the candidates it carried, and a retried one counts
   * them once. {@code stopped} is null, {@code model-unavailable}, {@code invalid-curation} (a batch and then its
   * front half both failed validation) or {@code woke}.
   */
  public record Outcome(Map<String, Decision> decisions, int asked, String stopped) {}

  private final MemoryStore store;
  private final ModelGateway model;

  public TopicCurator(MemoryStore store, ModelGateway model) {
    this.store = store;
    this.model = model;
  }

  /**
   * A hash of the subject's raw name and aliases, each lowercased, then sorted. The resolver title-cases the name
   * but keeps aliases as written, so lowercasing keeps a swap of which spelling is the name from re-asking.
   */
  public static String namesHash(Subject s) {
    List<String> names = new ArrayList<>();
    names.add(s.name().toLowerCase(Locale.ROOT));
    s.aliases().forEach(a -> names.add(a.toLowerCase(Locale.ROOT)));
    names.sort(Comparator.naturalOrder());
    return Hash.hash128(String.join("\u0000", names));
  }

  /**
   * Decides the candidates that need it, in batches by prior, each batch seeing the topics kept so far. A batch
   * whose reply fails validation is retried once at half its size, its front half by prior, and the run goes on
   * when that half succeeds. A model failure, a timeout, a failed retry or {@code wake} (polled before each batch)
   * ends the run; decisions saved before it stay. Afterwards only the candidates keep a stored decision.
   */
  public Outcome curate(String profileId, String profileName, List<Subject> candidates, Map<String, Hint> hints,
                        boolean force, WikiProperties cfg, BooleanSupplier wake) {
    Map<String, Subject> byId = new LinkedHashMap<>();
    candidates.forEach(c -> byId.put(c.id(), c));
    Map<String, Decision> current = new LinkedHashMap<>(store.readWiki(w -> w.decisions(profileId)));
    current.keySet().retainAll(byId.keySet());
    Instant now = Instant.now();
    List<Subject> pending = candidates.stream().filter(c -> needs(c, current.get(c.id()), byId.keySet(), force, cfg, now))
      .sorted(BY_PRIOR).toList();
    Set<String> asked = new HashSet<>();
    String stopped = null;
    int at = 0;
    // The size of the half batch being retried; 0 while batches are fresh.
    int retry = 0;
    while (at < pending.size()) {
      if (wake.getAsBoolean()) {
        stopped = WOKE;
        break;
      }
      int size = retry > 0 ? retry : Math.max(1, cfg.curationBatch());
      List<Subject> batch = pending.subList(at, Math.min(pending.size(), at + size));
      Fit fit = fitted(profileName, kept(current, byId, batch), batch, hints, cfg.inputTokens());
      if (fit.batch().isEmpty()) {
        Subject skipped = batch.getFirst();
        LOG.warn("wiki curation for profile={} skipped candidate {} ({}): its prompt alone exceeds input-tokens",
          profileId, skipped.id(), skipped.title());
        at++;
        retry = 0;
        continue;
      }
      List<Subject> sent = fit.batch();
      sent.forEach(c -> asked.add(c.id()));
      try {
        List<Decision> decided = ask(fit.prompt(), sent, byId, cfg);
        store.writeWiki(w -> {
          w.saveDecisions(profileId, decided);
          return null;
        });
        decided.forEach(d -> current.put(d.subjectId(), d));
        at += sent.size();
        retry = 0;
      } catch (ModelUnavailableException e) {
        LOG.warn("wiki curation for profile={} stopped: {}", profileId, e.getMessage());
        stopped = MODEL_UNAVAILABLE;
        break;
      } catch (WikiException e) {
        if (INVALID.equals(e.getMessage()) && retry == 0) {
          LOG.info("wiki curation for profile={}: a batch of {} failed validation, retrying its front half",
            profileId, sent.size());
          retry = Math.max(1, sent.size() / 2);
          continue;
        }
        LOG.warn("wiki curation for profile={} stopped: {}", profileId, e.getMessage());
        stopped = WikiModelCall.TIMEOUT.equals(e.getMessage()) ? MODEL_UNAVAILABLE : INVALID_STOP;
        break;
      }
    }
    Set<String> keep = Set.copyOf(byId.keySet());
    store.writeWiki(w -> {
      w.keepDecisions(profileId, keep);
      return null;
    });
    return new Outcome(Map.copyOf(current), asked.size(), stopped);
  }

  /** One model call for {@code sent}, its reply validated and stamped with support, names, time and model. */
  private List<Decision> ask(String prompt, List<Subject> sent, Map<String, Subject> byId, WikiProperties cfg) {
    var usage = new InferenceUsageAccumulator();
    String raw = WikiModelCall.run(() -> model.writeWikiCuration(prompt), usage, cfg.timeoutSeconds());
    Set<String> batchIds = new LinkedHashSet<>();
    sent.forEach(s -> batchIds.add(s.id()));
    ServedBy served = usage.servedBy(Slot.BIG).stream().reduce((first, second) -> second).orElse(null);
    return CurationValidator.parse(raw, batchIds, byId.keySet()).stream()
      .map(d -> new Decision(d.subjectId(), d.action(), d.title(), d.intoId(), d.reason(),
        byId.get(d.subjectId()).support(), namesHash(byId.get(d.subjectId())), Instant.now(), served)).toList();
  }

  private static boolean needs(Subject s, Decision d, Set<String> candidateIds, boolean force, WikiProperties cfg,
                               Instant now) {
    return force || d == null || s.support() >= GROWTH * d.support() || !namesHash(s).equals(d.namesHash())
      || d.decidedAt() == null || d.decidedAt().isBefore(now.minus(Duration.ofDays(cfg.recurateDays())))
      || (d.intoId() != null && !candidateIds.contains(d.intoId()));
  }

  /** The current topics, other than the batch's own, by prior, at most 150. */
  private static List<Subject> kept(Map<String, Decision> current, Map<String, Subject> byId, List<Subject> batch) {
    Set<String> inBatch = new LinkedHashSet<>();
    batch.forEach(b -> inBatch.add(b.id()));
    return current.values().stream().filter(d -> "topic".equals(d.action()) && !inBatch.contains(d.subjectId()))
      .filter(d -> byId.containsKey(d.subjectId()))
      .map(d -> titled(byId.get(d.subjectId()), d.title())).sorted(BY_PRIOR).limit(MAX_KEPT).toList();
  }

  /** The subject shown under the title the model chose for it, else its own. */
  private static Subject titled(Subject s, String title) {
    if (title == null) return s;
    return new Subject(s.id(), s.kind(), title, s.name(), s.aliases(), s.entityType(), s.entityIds(), s.clusterIds(),
      s.synthesisIds(), s.memoryIds(), s.support(), s.prior(), s.places(), s.share(), s.state(), s.parentId(),
      s.signature());
  }

  /** A batch and the prompt rendered for it. */
  private record Fit(List<Subject> batch, String prompt) {}

  /** The longest leading part of {@code batch} whose prompt fits {@code inputTokens}; empty when even one does not. */
  private static Fit fitted(String profileName, List<Subject> kept, List<Subject> batch,
                            Map<String, Hint> hints, int inputTokens) {
    for (int n = batch.size(); n > 0; n--) {
      List<Subject> part = List.copyOf(batch.subList(0, n));
      String prompt = WikiPrompts.curation(profileName, kept, part, hints);
      if (Tokens.estimate(prompt) <= inputTokens) {
        return new Fit(part, prompt);
      }
    }
    return new Fit(List.of(), null);
  }
}
