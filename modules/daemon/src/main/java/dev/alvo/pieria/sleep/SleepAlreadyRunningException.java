package dev.alvo.pieria.sleep;

import java.util.UUID;

/** A manual sleep was requested for a profile that is already sleeping; carries the running task. */
public class SleepAlreadyRunningException extends RuntimeException {
  private final UUID taskId;

  public SleepAlreadyRunningException(UUID taskId) {
    super("A sleep is already running for this profile (task " + taskId + ")");
    this.taskId = taskId;
  }

  /** The task of the sleep that is already running. */
  public UUID taskId() {
    return taskId;
  }
}
