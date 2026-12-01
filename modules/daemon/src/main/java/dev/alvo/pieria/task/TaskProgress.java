package dev.alvo.pieria.task;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Mutable task-scoped owner of ordered, named progress lanes.
 */
public final class TaskProgress {

  private final UUID taskId;
  private final AtomicReference<TaskSnapshot> snapshot;
  private final BooleanSupplier cancelled;
  private final Map<String, TaskLane> lanes = new LinkedHashMap<>();

  TaskProgress(UUID taskId, AtomicReference<TaskSnapshot> snapshot, BooleanSupplier cancelled) {
    this.taskId = taskId;
    this.snapshot = snapshot;
    this.cancelled = cancelled;
  }

  /**
   * The id of the task this work runs as. A retried task runs the same work again under a new id, so
   * work that records its task reads it here rather than keeping the id {@link TaskRegistry#submit}
   * returned.
   */
  public UUID taskId() {
    return taskId;
  }

  /**
   * Return the stable handle for {@code name}, creating a queued lane on first use.
   */
  public synchronized TaskLane lane(String name) {
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("task lane name must not be blank");
    }
    checkCancelled();
    return lanes.computeIfAbsent(name, laneName -> {
      snapshot.updateAndGet(current -> current.addLane(laneName));
      return new TaskLane(laneName, this);
    });
  }

  public void checkCancelled() {
    if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
      throw new TaskCancelledException();
    }
  }

  void update(String name, TaskLaneState state, String phase, int done, int total) {
    checkCancelled();
    snapshot.updateAndGet(current -> current.updateLane(name, state, phase, done, total));
  }

  TaskLaneSnapshot laneSnapshot(String name) {
    return snapshot.get().lanes().stream()
      .filter(lane -> lane.name().equals(name))
      .findFirst()
      .orElseThrow(() -> new IllegalStateException("unknown task lane " + name));
  }
}
