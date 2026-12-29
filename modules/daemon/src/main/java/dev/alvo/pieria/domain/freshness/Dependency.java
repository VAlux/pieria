package dev.alvo.pieria.domain.freshness;

import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A person's link from one assertion revision to something it rests on, as read at one snapshot. A change of the target
 * asks for a review and never touches the claim. One is only built when the claim and the target are both readable, so
 * holding it is permission to show both.
 *
 * @param observationId what the reader was shown of the target; a review must name it, so nobody accepts an unseen change
 * @param granularity   what was compared: a symbol whose body has no fingerprint is compared as its whole {@code file}
 * @param movedTo       where the target seems to have gone, or null; only a suggestion
 * @param opened        the transaction that created the link, which orders lists
 */
public record Dependency(String id, String profileId, Claim claim, Target target, State state, Reason reason,
                         String granularity, Target movedTo, String versionId, String observationId, Instant linkedAt,
                         Instant checkedAt, long opened) {

  public record Claim(String memoryId, String revisionId, String type, String content) {
  }

  public enum Kind {
    CODE_FILE, CODE_SYMBOL, HARVEST_ITEM, DOCUMENT_PART, ASSERTION;

    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }

    public static Kind fromWire(String value) {
      return valueOf(value.toUpperCase(Locale.ROOT));
    }
  }

  /** Worst first, which is the order a reader needs them in. */
  public enum State {
    SOURCE_MISSING, NEEDS_REVIEW, UNKNOWN, CURRENT;

    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }

    public static State fromWire(String value) {
      for (State state : values()) {
        if (state.wire().equals(value)) {
          return state;
        }
      }
      throw new IllegalArgumentException("state must be needs_review, source_missing, unknown or current");
    }

    /** Whether a reader of the claim must be warned. */
    public boolean affected() {
      return this == SOURCE_MISSING || this == NEEDS_REVIEW;
    }
  }

  public enum Reason {
    CHANGED(State.NEEDS_REVIEW, "changed"),
    MOVED(State.NEEDS_REVIEW, "seems to have moved"),
    NOT_FOUND(State.NEEDS_REVIEW, "is no longer in its file"),
    AMBIGUOUS(State.NEEDS_REVIEW, "can no longer be told apart from similar content"),
    REVISED(State.NEEDS_REVIEW, "was corrected"),
    VALIDITY_CHANGED(State.NEEDS_REVIEW, "now holds for a different time"),
    NO_LONGER_HOLDS(State.NEEDS_REVIEW, "no longer holds"),
    MISSING(State.SOURCE_MISSING, "is gone"),
    UNREADABLE(State.UNKNOWN, "could not be read"),
    NOT_OBSERVED(State.UNKNOWN, "has not been observed"),
    HISTORY(State.UNKNOWN, "cannot be checked for a past date"),
    UNCHANGED(State.CURRENT, "is unchanged");

    private final State state;
    private final String phrase;

    Reason(State state, String phrase) {
      this.state = state;
      this.phrase = phrase;
    }

    public State state() {
      return state;
    }

    /** What happened to the target, to follow "which". */
    public String phrase() {
      return phrase;
    }

    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * Something the daemon can observe. {@code container}, {@code item} and {@code detail} locate it (V24 says how for each
   * kind); {@code label} names it for a person, is read from the live rows and takes no part in identity.
   */
  public record Target(Kind kind, String container, String item, String detail, String label) {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The locator as one opaque string, which is how clients name a target. */
    public String ref() {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(
        JSON.writeValueAsString(List.of(kind.wire(), container, item, detail)).getBytes(StandardCharsets.UTF_8));
    }

    /** @throws IllegalArgumentException when {@code ref} was not made by {@link #ref} */
    public static Target fromRef(String ref) {
      try {
        String[] parts = JSON.readValue(new String(Base64.getUrlDecoder().decode(ref), StandardCharsets.UTF_8), String[].class);
        return new Target(Kind.fromWire(parts[0]), parts[1], parts[2], parts[3], null);
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("invalid dependency target");
      }
    }

    public Target labelled(String text) {
      return new Target(kind, container, item, detail, text);
    }

    public String noun() {
      return switch (kind) {
        case CODE_FILE -> "file";
        case CODE_SYMBOL -> "code";
        case HARVEST_ITEM -> "source item";
        case DOCUMENT_PART -> "document";
        case ASSERTION -> "memory";
      };
    }
  }

  /** What a person did with a link. */
  public enum Action {
    ATTACH, CONFIRM, RELINK, DETACH;

    private static final Set<Action> REVIEWS = Set.of(CONFIRM, RELINK, DETACH);

    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }

    public static Action review(String value) {
      return REVIEWS.stream().filter(action -> action.wire().equals(value)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("action must be confirm, relink or detach"));
    }
  }

  /**
   * A link worth making between a memory and code its text names. {@code fingerprint} is what the target holds, which must
   * still be so when a person accepts.
   */
  public record Suggestion(String memoryId, String revisionId, String content, Target target, String fingerprint) {
  }

  /** One suggestion that a person accepts or dismisses, as it was shown. */
  public record Request(String revisionId, Target target, String fingerprint) {
  }

  public enum Outcome {
    /** {@code STALE}: the memory or the target changed since it was shown, so nothing was linked. */
    LINKED, EXISTS, STALE;

    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** A link, and whether the call that returned it created it. */
  public record Attached(Dependency dependency, boolean created) {
  }
}
