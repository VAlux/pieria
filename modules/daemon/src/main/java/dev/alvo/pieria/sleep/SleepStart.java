package dev.alvo.pieria.sleep;

import java.util.UUID;

/**
 * The task a {@link SleepService#start} call resolved to. {@code alreadyRunning} is true when the
 * profile was already sleeping and {@code taskId} is that earlier run's task, not a new one.
 */
public record SleepStart(UUID taskId, boolean alreadyRunning) {
}
