package dev.alvo.pieria.model.slots;

/**
 * Thread-bound instruction to {@link ModelSlots} to use one role of a slot and never the other, for
 * example to test a fallback on purpose. While a role is forced, a failure propagates as it is and
 * the slot's fallback state is not switched. Bound the same way as
 * {@link dev.alvo.pieria.model.usage.InferenceUsageSink}: worker threads do not inherit it.
 */
public final class ModelRoleOverride {

  private static final ThreadLocal<SlotRole> FORCED = new ThreadLocal<>();

  private ModelRoleOverride() {
  }

  /**
   * Force {@code role} on the current thread. The returned {@link Binding} restores the prior
   * binding when closed, so it is safe with try-with-resources and nests.
   */
  public static Binding force(SlotRole role) {
    SlotRole previous = FORCED.get();
    FORCED.set(role);
    return () -> {
      if (previous == null) {
        FORCED.remove();
      } else {
        FORCED.set(previous);
      }
    };
  }

  /**
   * The role forced on this thread, or {@code null} when nothing is bound.
   */
  public static SlotRole current() {
    return FORCED.get();
  }

  /**
   * A non-throwing {@link AutoCloseable} for try-with-resources binding.
   */
  public interface Binding extends AutoCloseable {
    @Override
    void close();
  }
}
