package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.api.response.ConflictResponse;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.memory.MemoryCitations;
import dev.alvo.pieria.domain.memory.MemoryOrigins;

import java.util.List;
import java.util.function.Function;

/** Maps the daemon's {@link Dispute} onto the wire {@link ConflictResponse}. */
public final class ConflictResponseConverter {

  private static final int EXCERPT = 1000;

  private ConflictResponseConverter() {
  }

  public static ConflictResponse convert(Dispute dispute, String profile) {
    return new ConflictResponse(dispute.id(), profile, dispute.open() ? "open" : "explained", version(dispute.version()),
      side(dispute.left()), side(dispute.right()), null);
  }

  public static ConflictResponse convert(Dispute.History history, String profile) {
    ConflictResponse current = convert(history.dispute(), profile);
    return new ConflictResponse(current.id(), profile, current.state(), current.version(), current.left(), current.right(),
      history.versions().stream().map(ConflictResponseConverter::version).toList());
  }

  /** The notices as DTOs, or null (left out of the JSON) when there are none. {@code owner} names a notice's profile. */
  public static List<ConflictResponse.Notice> notices(List<Dispute.Notice> notices, Function<Dispute.Notice, String> owner) {
    return notices.isEmpty() ? null : notices.stream().map(notice -> new ConflictResponse.Notice(notice.memoryIds(),
      convert(notice.dispute(), owner.apply(notice)))).toList();
  }

  private static ConflictResponse.Side side(Dispute.Side side) {
    String text = side.content().strip();
    return new ConflictResponse.Side(side.memoryId(), side.revisionId(), side.type(),
      text.length() <= EXCERPT ? text : text.substring(0, EXCERPT - 1) + "…",
      MemoryOrigins.parse(side.payload()).orElse(null), MemoryCitations.parse(side.payload()).orElse(null),
      side.validFrom(), side.validTo());
  }

  private static ConflictResponse.Version version(Dispute.Version version) {
    return new ConflictResponse.Version(version.id(), version.action().wire(), version.author(), version.reason(),
      version.explanation(), version.recordedFrom(), version.recordedTo());
  }
}
