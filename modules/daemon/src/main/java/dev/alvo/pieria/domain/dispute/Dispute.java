package dev.alvo.pieria.domain.dispute;

import dev.alvo.pieria.domain.memory.MemoryCitations;
import dev.alvo.pieria.domain.memory.MemoryOrigins;

import java.time.Instant;
import java.util.List;

/**
 * A person's record that two assertion revisions of one profile disagree, as read at one snapshot. It never supersedes
 * or changes either side. A dispute is only ever built when both sides are visible at the snapshot and pass the
 * reader's filters, so holding one is permission to show both.
 *
 * <p>The API calls this a conflict. In code "conflict" already means the automatic, same-source supersession decided by
 * the model, which this has nothing to do with.
 */
public record Dispute(String id, String profileId, Side left, Side right, Version version) {

  /** One assertion revision and the memory it states, with the validity it has at the snapshot. */
  public record Side(String memoryId, String revisionId, String type, String content, String sessionId, String payload,
                     Instant validFrom, Instant validTo) {

    /** Where the side comes from: its outside label and document, or {@code own}. */
    public String label() {
      String source = MemoryOrigins.label(payload).orElse("own");
      return MemoryCitations.parse(payload)
        .map(c -> source + " · " + (c.title() == null ? c.documentId() : c.title()) + (c.label() == null ? "" : ", " + c.label()))
        .orElse(source);
    }
  }

  /** {@code explanation} is set only on an {@code explain} version, which keeps the reason it answers. */
  public record Version(String id, Action action, String author, String reason, String explanation,
                        Instant recordedFrom, Instant recordedTo) {
  }

  public enum Action {
    OPEN, EXPLAIN, REOPEN;

    public String wire() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }

    public static Action fromWire(String value) {
      return valueOf(value.toUpperCase(java.util.Locale.ROOT));
    }
  }

  /** Which disputes a list returns. */
  public enum State {
    OPEN, EXPLAINED, ALL;

    public static State fromWire(String value) {
      return switch (value) {
        case "open" -> OPEN;
        case "explained" -> EXPLAINED;
        case "all" -> ALL;
        default -> throw new IllegalArgumentException("state must be open, explained or all");
      };
    }
  }

  /** A dispute, and whether the call that returned it created it. */
  public record Opened(Dispute dispute, boolean created) {
  }

  /** A dispute and every version of it recorded by the snapshot, oldest first. */
  public record History(Dispute dispute, List<Version> versions) {
  }

  /** An open dispute and which of the memories asked about it touches, in the order they were asked. */
  public record Notice(Dispute dispute, List<String> memoryIds) {
  }

  /** One page of a profile's disputes; {@code nextSequence} is null on the last page. */
  public record Page(List<Dispute> disputes, Long nextSequence) {
  }

  public boolean open() {
    return version.action() != Action.EXPLAIN;
  }

  public List<Side> sides() {
    return List.of(left, right);
  }

  public boolean touches(String memoryId) {
    return left.memoryId().equals(memoryId) || right.memoryId().equals(memoryId);
  }

  /** The side that does not state {@code memoryId}. */
  public Side counterpart(String memoryId) {
    return left.memoryId().equals(memoryId) ? right : left;
  }
}
