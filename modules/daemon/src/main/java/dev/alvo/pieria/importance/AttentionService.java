package dev.alvo.pieria.importance;

import dev.alvo.pieria.api.response.ExportLineResponse.ExportAttention;
import dev.alvo.pieria.api.response.NowResponse;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.Attention;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.importance.NowRow;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.domain.profile.ProfileScope;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.importance.AttentionChange.AnchorOverride;
import dev.alvo.pieria.importance.Urgency.Effective;
import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The person's corrections to what matters now: an importance, a date, a pin, a dismissal. A
 * correction always wins over the model's judgement and is kept apart from it, so clearing it brings
 * the model's value back.
 */
@Service
public class AttentionService {

  private static final String PERSON = "person";

  private final MemoryStore store;
  private final EffectiveConfigResolver config;
  private final NowService now;

  public AttentionService(MemoryStore store, EffectiveConfigResolver config, NowService now) {
    this.store = store;
    this.config = config;
    this.now = now;
  }

  /**
   * Applies {@code change} to the memory's corrections and returns the memory as the Now screen shows
   * it now. The memory must be visible (or not started yet), not forgotten and in the profile's
   * subtree; its corrections are stored under the profile that owns it. An unassessed memory keeps
   * its correction, and is shown from a neutral placeholder assessment that is not stored.
   *
   * @throws NotFoundException when the profile is unknown or the memory is not on its screen
   */
  public NowView.ItemView correct(String profileName, String memoryId, AttentionChange change) {
    Profile profile = store.findProfile(profileName).orElseThrow(() -> NotFoundException.profile(profileName));
    Instant at = Instant.now();
    TemporalSnapshot snapshot = store.temporalSnapshot(null, null);
    ProfileScope scope = new ProfileScope(profile.id(), store.profileSubtree(profile.id()));
    NowRow row = store.atProfileScope(scope, () -> store.nowRows(profile.id(), snapshot)).stream()
      .filter(candidate -> candidate.memory().id().equals(memoryId))
      .findFirst()
      .orElseThrow(() -> NotFoundException.memory(memoryId));

    Attention updated = apply(change, row.attention(), memoryId, row.profileId(), at);
    if (!store.saveAttention(updated)) {
      throw NotFoundException.memory(memoryId); // forgotten since it was read
    }

    NowRow corrected = new NowRow(row.memory(), row.profileId(), row.profileName(), row.assessment(), updated);
    return now.item(corrected, config.resolve(profile.id()).importance(), snapshot.asOf(), !scope.isSingle());
  }

  /**
   * The judgements to export with {@code memoryIds}: for each memory that has an assessment or a
   * correction, the importance and date in force and who set them. A model's judgement is exported as
   * such. Memories with neither are absent. A memory the person corrected but nothing assessed reports
   * only what the person set.
   */
  public Map<String, ExportAttention> exportAttention(String profileName, Collection<String> memoryIds) {
    store.findProfile(profileName).orElseThrow(() -> NotFoundException.profile(profileName));
    if (memoryIds.isEmpty()) {
      return Map.of();
    }
    Map<String, Assessment> assessments = store.assessments(memoryIds);
    Map<String, Attention> attentions = store.attentions(memoryIds);
    Map<String, ExportAttention> exported = new LinkedHashMap<>();
    for (String id : memoryIds) {
      Assessment assessment = assessments.get(id);
      Attention attention = attentions.get(id);
      if (assessment == null && attention == null) {
        continue;
      }
      exported.put(id, exportOf(assessment, attention));
    }
    return exported;
  }

  /** The wire form of an anchor; null when it says there is no date. */
  public static NowResponse.AnchorView anchorView(Anchor anchor, String setBy) {
    if (anchor == null || anchor.kind() == AnchorKind.NONE) {
      return null;
    }
    return new NowResponse.AnchorView(anchor.kind().wire(), anchor.status() == null ? null : anchor.status().wire(),
      anchor.value(), anchor.precision() == null ? null : anchor.precision().wire(), anchor.phrase(), setBy);
  }

  private static ExportAttention exportOf(Assessment assessment, Attention attention) {
    Assessment judged = assessment != null ? assessment : neutral(attention);
    Effective effective = Urgency.effective(judged, attention);
    boolean importanceKnown = assessment != null || PERSON.equals(effective.importanceSetBy());
    boolean anchorKnown = assessment != null || PERSON.equals(effective.anchorSetBy());
    return new ExportAttention(
      importanceKnown ? effective.importance().wire() : null,
      importanceKnown ? effective.importanceSetBy() : null,
      anchorKnown ? anchorView(effective.anchor(), effective.anchorSetBy()) : null,
      assessment == null ? null : assessment.reason(),
      effective.pinned(),
      effective.dismissedAt() == null ? null : effective.dismissedAt().toString(),
      assessment == null || assessment.assessedAt() == null ? null : assessment.assessedAt().toString());
  }

  /** Stands in for a missing assessment so the person's values can be read through {@link Urgency#effective}. */
  private static Assessment neutral(Attention attention) {
    return new Assessment(attention.memoryId(), attention.profileId(), Importance.NORMAL, Anchor.NONE, null, "none",
      null, null, null, null, null);
  }

  private static Attention apply(AttentionChange change, Attention current, String memoryId, String profileId,
                                 Instant at) {
    Importance importance = current == null ? null : current.importance();
    AnchorKind kind = current == null ? null : current.anchorKind();
    String value = current == null ? null : current.anchorValue();
    AnchorPrecision precision = current == null ? null : current.anchorPrecision();
    boolean pinned = current != null && current.pinned();
    Instant dismissedAt = current == null ? null : current.dismissedAt();

    if (change.importance().present()) {
      importance = change.importance().value();
    }
    if (change.anchor().present()) {
      AnchorOverride anchor = change.anchor().value();
      kind = anchor == null ? null : anchor.kind();
      value = anchor == null ? null : anchor.value();
      precision = anchor == null ? null : anchor.precision();
    }
    if (change.pinned() != null) {
      pinned = change.pinned();
    }
    if (change.dismissed() != null) {
      dismissedAt = change.dismissed() ? at : null;
    }
    return new Attention(memoryId, profileId, importance, kind, value, precision, pinned, dismissedAt, at);
  }
}
