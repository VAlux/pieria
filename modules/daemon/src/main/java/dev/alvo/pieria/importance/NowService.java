package dev.alvo.pieria.importance;

import dev.alvo.pieria.api.response.GeneratedBy;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.ImportanceProperties;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.AssessmentCounts;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.importance.NowRow;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryCitations;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.domain.profile.ProfileScope;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.importance.Urgency.Effective;
import dev.alvo.pieria.importance.Urgency.Placement;
import dev.alvo.pieria.importance.Urgency.Ranked;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The Now screen: the memories of a profile and its sub-profiles, judged and placed into the four
 * Eisenhower groups at one moment. Urgency is computed here on every read from the stored
 * judgements and the person's corrections, never stored.
 */
@Service
public class NowService {

  /** The classifier name of the placeholder assessment, which is never stored and is not a rule's. */
  private static final String PLACEHOLDER_CLASSIFIER = "none";

  private static final int MAX_LIMIT = 200;
  private static final int GROUP_COUNT = 4;
  private static final List<String> TITLES = List.of("Important and urgent", "Important, not urgent",
    "Urgent, not important", "Neither");

  private final MemoryStore store;
  private final EffectiveConfigResolver config;

  public NowService(MemoryStore store, EffectiveConfigResolver config) {
    this.store = store;
    this.config = config;
  }

  /**
   * Reads the screen.
   *
   * @param asOf             the moment to read at (ISO timestamp with an offset); null for now
   * @param group            one group to read, 1 to 4; null for the first page of all four
   * @param limit            items per group page, 1 to 200
   * @param cursor           the offset a page starts at, as a {@link NowView.GroupView#nextCursor()}; read
   *                         only together with {@code group}
   * @param includeDismissed whether to show what the person dismissed
   * @throws IllegalArgumentException when {@code limit}, {@code group}, {@code cursor} or {@code asOf} is invalid
   */
  public NowView now(String profileName, String asOf, Integer group, int limit, String cursor,
                     boolean includeDismissed) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
    }
    if (group != null && (group < 1 || group > GROUP_COUNT)) {
      throw new IllegalArgumentException("group must be between 1 and " + GROUP_COUNT);
    }
    int offset = parseCursor(cursor);
    Profile profile = store.findProfile(profileName).orElseThrow(() -> NotFoundException.profile(profileName));

    TemporalSnapshot snapshot = store.temporalSnapshot(asOf, null);
    ProfileScope scope = new ProfileScope(profile.id(), store.profileSubtree(profile.id()));
    List<NowRow> rows = store.atProfileScope(scope, () -> store.nowRows(profile.id(), snapshot));
    ImportanceProperties settings = config.resolve(profile.id()).importance();
    AssessmentCounts counts = store.assessmentCounts(scope.ids());
    boolean multiSpace = !scope.isSingle();

    List<List<Placed>> byGroup = new ArrayList<>();
    for (int i = 0; i < GROUP_COUNT; i++) {
      byGroup.add(new ArrayList<>());
    }
    for (NowRow row : rows) {
      if (row.assessment() == null) {
        continue; // waiting or failed: counted, not placed
      }
      Placed placed = place(row, row.assessment(), settings, snapshot.asOf());
      if (placed.ranked().effective().dismissedAt() != null && !includeDismissed) {
        continue;
      }
      byGroup.get(placed.ranked().placement().group() - 1).add(placed);
    }

    List<NowView.GroupView> groups = new ArrayList<>();
    for (int number = 1; number <= GROUP_COUNT; number++) {
      if (group == null || group == number) {
        groups.add(page(number, byGroup.get(number - 1), group == null ? 0 : offset, limit, multiSpace, snapshot));
      }
    }
    return new NowView(snapshot.asOf(), multiSpace, counts.queued(), counts.failed(), groups);
  }

  /**
   * The memory as the screen shows it at {@code snapshot}. A memory with no assessment is placed from a
   * neutral placeholder (normal importance, no date) that is not stored, so the person's corrections
   * still show.
   */
  NowView.ItemView item(NowRow row, ImportanceProperties settings, TemporalSnapshot snapshot, boolean multiSpace) {
    Instant at = snapshot.asOf();
    Assessment assessment = row.assessment() != null ? row.assessment() : placeholder(row, at);
    return view(place(row, assessment, settings, at), multiSpace, disputed(List.of(row.memory().id()), snapshot));
  }

  private static Assessment placeholder(NowRow row, Instant at) {
    return new Assessment(row.memory().id(), row.profileId(), Importance.NORMAL, Anchor.NONE, null,
      PLACEHOLDER_CLASSIFIER, null, null, null, null, at);
  }

  /** Those of {@code memoryIds} with an open dispute. It is shown beside the judgement and never changes it. */
  private Set<String> disputed(List<String> memoryIds, TemporalSnapshot snapshot) {
    return store.openDisputes(memoryIds, snapshot).stream().flatMap(notice -> notice.memoryIds().stream())
      .collect(Collectors.toSet());
  }

  private NowView.GroupView page(int group, List<Placed> placed, int offset, int limit, boolean multiSpace,
                                 TemporalSnapshot snapshot) {
    List<Placed> ordered = new ArrayList<>(placed);
    ordered.sort(Comparator.comparing(Placed::ranked, Urgency.order(group)));
    int from = Math.min(offset, ordered.size());
    int to = (int) Math.min((long) from + limit, ordered.size());
    List<Placed> shown = ordered.subList(from, to);
    Set<String> disputed = disputed(shown.stream().map(p -> p.row().memory().id()).toList(), snapshot);
    List<NowView.ItemView> items = shown.stream().map(p -> view(p, multiSpace, disputed)).toList();
    return new NowView.GroupView(group, TITLES.get(group - 1), ordered.size(), items,
      to < ordered.size() ? String.valueOf(to) : null);
  }

  private static Placed place(NowRow row, Assessment assessment, ImportanceProperties settings, Instant at) {
    Effective effective = Urgency.effective(assessment, row.attention());
    Placement placement = Urgency.place(effective, at, settings.zoneId(), Urgency.Thresholds.of(settings));
    LocalDate statedOn = AssessmentRules.statedOn(row.memory());
    Instant statedAt = statedOn == null ? null : statedOn.atStartOfDay(ZoneOffset.UTC).toInstant();
    return new Placed(row, assessment, statedOn, new Ranked(row.memory().id(), effective, placement, statedAt));
  }

  private static NowView.ItemView view(Placed placed, boolean multiSpace, Set<String> disputed) {
    NowRow row = placed.row();
    Memory memory = row.memory();
    Effective effective = placed.ranked().effective();
    Placement placement = placed.ranked().placement();
    String sourceLabel = MemoryOrigins.label(memory.payload()).orElse(null);
    return new NowView.ItemView(memory.id(), memory.content(), memory.type().wire(),
      multiSpace ? row.profileName() : null, sourceLabel, effective.importance(), effective.importanceSetBy(),
      effective.anchor(), effective.anchorSetBy(), placement.label(), placement.urgent(), placement.days(),
      placed.assessment().reason(), effective.pinned(), effective.dismissedAt() != null, placed.statedOn(),
      MemoryCitations.parse(memory.payload()).orElse(null), generatedBy(placed.assessment()),
      disputed.contains(memory.id()));
  }

  /** The small slot's member that judged {@code assessment}; null for a rule or a placeholder. */
  private static GeneratedBy generatedBy(Assessment assessment) {
    if (assessment.generatedRole() == null) {
      return null;
    }
    return new ServedBy(Slot.SMALL, SlotRole.fromWire(assessment.generatedRole()), assessment.generatedProvider(),
      assessment.model()).toGeneratedBy();
  }

  private static int parseCursor(String cursor) {
    if (cursor == null || cursor.isBlank()) {
      return 0;
    }
    try {
      int offset = Integer.parseInt(cursor.strip());
      if (offset < 0) {
        throw new IllegalArgumentException("cursor must be a non-negative integer");
      }
      return offset;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("cursor must be a non-negative integer", e);
    }
  }

  private record Placed(NowRow row, Assessment assessment, LocalDate statedOn, Ranked ranked) {
  }
}
