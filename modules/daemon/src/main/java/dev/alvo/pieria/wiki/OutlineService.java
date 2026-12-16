package dev.alvo.pieria.wiki;

import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.usage.InferenceUsageAccumulator;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.tools.Tokens;
import dev.alvo.pieria.wiki.WikiData.Outline;
import dev.alvo.pieria.wiki.WikiData.OutlineEntry;
import dev.alvo.pieria.wiki.WikiData.Refreshed;
import dev.alvo.pieria.wiki.WikiData.Section;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Keeps a profile's outline current: one big-slot call when the pages moved, Java reconciliation otherwise. */
@Service
public class OutlineService {
  private static final Logger LOG = LoggerFactory.getLogger(OutlineService.class);
  private static final String FALLBACK = "fallback";
  private static final int MAX_ALIASES = 5;
  private static final int MAX_RELATED = 5;
  private static final int SAMPLE_CHARS = 200;
  private static final int SAMPLE_CANDIDATES = 30;
  private static final ExecutorService CALLS = Executors.newVirtualThreadPerTaskExecutor();

  private final MemoryStore store;
  private final ModelGateway model;
  private final EffectiveConfigResolver config;

  public OutlineService(MemoryStore store, ModelGateway model, EffectiveConfigResolver config) {
    this.store = store;
    this.model = model;
    this.config = config;
  }

  /**
   * Regenerates the outline when none is stored, when the stored one is the fallback, when {@code force} is set
   * or when the pages drifted past {@code outlineDrift} from the page set the stored outline was generated for;
   * otherwise reconciles the stored one, which keeps that page set as the baseline. A failed or invalid model
   * answer keeps the previous model outline (reconciled) or, with none, uses the fallback; so does a call that
   * outlives {@code timeoutSeconds}. The prompt holds the most central pages that fit {@code inputTokens}; the
   * rest are placed by reconciliation. The model is called outside any storage callback.
   */
  public Refreshed refresh(String profileId, String profileName, List<Subject> pages,
                           Map<String, List<String>> related, boolean force) {
    Set<String> pageIds = new LinkedHashSet<>();
    pages.forEach(p -> pageIds.add(p.id()));
    if (pages.isEmpty()) {
      return save(profileId, new Outline(List.of(), pageIds, FALLBACK, null, Instant.now()), FALLBACK);
    }
    Outline previous = store.readWiki(w -> w.outline(profileId)).orElse(null);
    WikiProperties cfg = config.resolve(profileId).wiki();
    boolean regenerate = force || previous == null || FALLBACK.equals(previous.source())
      || Outlines.drift(previous.pageIds(), pageIds) > cfg.outlineDrift();
    if (!regenerate) {
      return save(profileId, reconciled(previous, pages, related), "kept");
    }
    var usage = new InferenceUsageAccumulator();
    try {
      List<OutlineEntry> entries = budgeted(profileName, entries(pages, related), cfg.inputTokens());
      Set<String> prompted = new LinkedHashSet<>();
      entries.forEach(e -> prompted.add(e.id()));
      String raw = call(WikiPrompts.outline(profileName, entries), usage, cfg.timeoutSeconds());
      List<Section> sections = Outlines.reconcile(OutlineValidator.parse(raw, prompted), pages, related);
      ServedBy served = usage.servedBy(Slot.BIG).stream().reduce((first, second) -> second).orElse(null);
      return save(profileId, new Outline(sections, pageIds, "model", served, Instant.now()), "model");
    } catch (ModelUnavailableException | WikiException e) {
      LOG.warn("wiki outline for profile={} not generated: {}", profileId, e.getMessage());
    }
    if (previous != null && !FALLBACK.equals(previous.source())) {
      return save(profileId, reconciled(previous, pages, related), "kept");
    }
    return save(profileId,
      new Outline(OutlineFallback.byKind(pages), pageIds, FALLBACK, null, Instant.now()), FALLBACK);
  }

  /**
   * The most central entries whose prompt fits {@code inputTokens}: the least central are dropped first. Every
   * entry is a fixed part of the prompt, so dropping from the end until it fits is exact.
   */
  private static List<OutlineEntry> budgeted(String profileName, List<OutlineEntry> entries, int inputTokens) {
    int n = entries.size();
    while (n > 0 && Tokens.estimate(WikiPrompts.outline(profileName, entries.subList(0, n))) > inputTokens) {
      n--;
    }
    return List.copyOf(entries.subList(0, n));
  }

  /**
   * One outline call bounded by {@code timeoutSeconds}; a timeout fails like the model did. The usage binding
   * is thread-local, so it is made on the thread that calls the model.
   *
   * @throws TaskCancelledException when this thread is interrupted while it waits
   */
  private String call(String prompt, InferenceUsageAccumulator usage, int timeoutSeconds) {
    Future<String> call = CALLS.submit(() -> {
      try (var ignored = InferenceUsageSink.bind(usage)) {
        return model.writeWikiOutline(prompt);
      }
    });
    try {
      return call.get(timeoutSeconds, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      call.cancel(true);
      throw new WikiException(504, "model_timeout");
    } catch (InterruptedException e) {
      call.cancel(true);
      Thread.currentThread().interrupt();
      throw new TaskCancelledException();
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException runtime) throw runtime;
      throw new IllegalStateException(e.getCause());
    }
  }

  /** The previous outline made current; its page ids stay those it was generated for, the drift baseline. */
  private static Outline reconciled(Outline previous, List<Subject> pages, Map<String, List<String>> related) {
    return new Outline(Outlines.reconcile(previous.sections(), pages, related), previous.pageIds(), previous.source(),
      previous.generatedBy(), previous.createdAt());
  }

  private Refreshed save(String profileId, Outline outline, String action) {
    store.writeWiki(w -> {
      w.saveOutline(profileId, outline);
      return null;
    });
    return new Refreshed(outline, action);
  }

  /** One entry per page, most central first. */
  private List<OutlineEntry> entries(List<Subject> pages, Map<String, List<String>> related) {
    return pages.stream().sorted(Comparator.comparingDouble(Subject::centrality).reversed().thenComparing(Subject::id))
      .map(p -> new OutlineEntry(p.id(), p.title(), p.kind().wire(), p.support(),
      p.aliases().stream().limit(MAX_ALIASES).toList(),
      related.getOrDefault(p.id(), List.of()).stream().limit(MAX_RELATED).toList(), sample(p))).toList();
  }

  /** Up to 200 characters of the page's most recently stored memory. */
  private String sample(Subject page) {
    return page.memoryIds().stream().sorted().limit(SAMPLE_CANDIDATES)
      .map(id -> store.findMemoryById(id).orElse(null))
      .filter(m -> m != null && m.content() != null)
      .max(Comparator.comparing(Memory::createdAt, Comparator.nullsFirst(Comparator.naturalOrder())))
      .map(m -> m.content().strip())
      .map(c -> c.length() > SAMPLE_CHARS ? c.substring(0, SAMPLE_CHARS) : c)
      .orElse("");
  }
}
