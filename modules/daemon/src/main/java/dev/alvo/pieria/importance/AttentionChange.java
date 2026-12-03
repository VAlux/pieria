package dev.alvo.pieria.importance;

import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.Importance;

/**
 * A change to the person's corrections of one memory. A field left out stays as it was.
 *
 * @param importance the importance to force; present with a null value to go back to the model's
 * @param anchor     the date to force; present with a null value to go back to the model's
 * @param pinned     whether to pin the memory to the top of its group; null leaves it as it is
 * @param dismissed  whether to hide the memory; null leaves it as it is
 */
public record AttentionChange(Field<Importance> importance, Field<AnchorOverride> anchor, Boolean pinned,
                              Boolean dismissed) {

  public AttentionChange {
    importance = importance == null ? Field.absent() : importance;
    anchor = anchor == null ? Field.absent() : anchor;
  }

  /** One optional field: left out, set to a value, or (present with a null value) cleared. */
  public record Field<T>(boolean present, T value) {

    private static final Field<?> ABSENT = new Field<>(false, null);

    @SuppressWarnings("unchecked")
    public static <T> Field<T> absent() {
      return (Field<T>) ABSENT;
    }

    public static <T> Field<T> set(T value) {
      return new Field<>(true, value);
    }

    public static <T> Field<T> clear() {
      return new Field<>(true, null);
    }
  }

  /**
   * A date the person gave. {@link AnchorKind#NONE} says the memory has no date, and carries neither
   * a value nor a precision; any other kind needs both.
   */
  public record AnchorOverride(AnchorKind kind, String value, AnchorPrecision precision) {

    public AnchorOverride {
      if (kind == null) {
        throw new IllegalArgumentException("anchor kind is required");
      }
      if (kind == AnchorKind.NONE) {
        if (value != null || precision != null) {
          throw new IllegalArgumentException("an anchor of kind none has no value");
        }
      } else if (value == null || value.isBlank() || precision == null) {
        throw new IllegalArgumentException("anchor kind " + kind.wire() + " needs a value");
      }
    }

    /** The "this has no date" override. */
    public static AnchorOverride none() {
      return new AnchorOverride(AnchorKind.NONE, null, null);
    }
  }
}
