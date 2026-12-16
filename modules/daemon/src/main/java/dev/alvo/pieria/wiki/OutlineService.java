package dev.alvo.pieria.wiki;

import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.usage.InferenceUsageAccumulator;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import dev.alvo.pieria.storage.MemoryStore;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Keeps a profile's outline current: one big-slot call when the pages moved, Java reconciliation otherwise. */
@Service
public class OutlineService {
  private static final Logger LOG = LoggerFactory.getLogger(OutlineService.class);
  private static final int MAX_ALIASES = 5;
  private static final int MAX_RELATED = 5;
  private static final int SAMPLE_CHARS = 200;
  private static final int SAMPLE_CANDIDATES = 30;

  private final MemoryStore store;
  private final ModelGateway model;
  private final EffectiveConfigResolver config;

  public OutlineService(MemoryStore store, ModelGateway model, EffectiveConfigResolver config) {
    this.store = store;
    this.model = model;
    this.config = config;
  }

  /**
   * Regenerates the outline when none is stored, when {@code force} is set or when the pages drifted past
   * {@code outlineDrift}; otherwise reconciles the stored one. A failed or invalid model answer keeps the
   * previous outline (reconciled) or, with none, uses the fallback. The model is called outside any
   * storage callback.
   */
  public Refreshed refresh(String profileId, String profileName, List<Subject> pages,
                           Map<String, List<String>> related, boolean force) {
    Set<String> pageIds = new LinkedHashSet<>();
    pages.forEach(p -> pageIds.add(p.id()));
    if (pages.isEmpty()) {
      return save(profileId, new Outline(List.of(), pageIds, "fallback", null, Instant.now()), "fallback");
    }
    Outline previous = store.readWiki(w -> w.outline(profileId)).orElse(null);
    double threshold = config.resolve(profileId).wiki().outlineDrift();
    boolean regenerate = force || previous == null || Outlines.drift(previous.pageIds(), pageIds) > threshold;
    if (!regenerate) {
      return save(profileId, reconciled(previous, pages, related, pageIds), "kept");
    }
    var usage = new InferenceUsageAccumulator();
    try (var ignored = InferenceUsageSink.bind(usage)) {
      String raw = model.writeWikiOutline(WikiPrompts.outline(profileName, entries(pages, related)));
      List<Section> sections = OutlineValidator.parse(raw, pageIds);
      ServedBy served = usage.servedBy(Slot.BIG).stream().reduce((first, second) -> second).orElse(null);
      return save(profileId, new Outline(sections, pageIds, "model", served, Instant.now()), "model");
    } catch (ModelUnavailableException | WikiException e) {
      LOG.warn("wiki outline for profile={} not generated: {}", profileId, e.getMessage());
    }
    if (previous != null) {
      return save(profileId, reconciled(previous, pages, related, pageIds), "kept");
    }
    return save(profileId,
      new Outline(OutlineFallback.byKind(pages), pageIds, "fallback", null, Instant.now()), "fallback");
  }

  private static Outline reconciled(Outline previous, List<Subject> pages, Map<String, List<String>> related,
                                    Set<String> pageIds) {
    return new Outline(Outlines.reconcile(previous.sections(), pages, related), pageIds, previous.source(),
      previous.generatedBy(), previous.createdAt());
  }

  private Refreshed save(String profileId, Outline outline, String action) {
    store.writeWiki(w -> {
      w.saveOutline(profileId, outline);
      return null;
    });
    return new Refreshed(outline, action);
  }

  private List<OutlineEntry> entries(List<Subject> pages, Map<String, List<String>> related) {
    return pages.stream().map(p -> new OutlineEntry(p.id(), p.title(), p.kind().wire(), p.support(),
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
