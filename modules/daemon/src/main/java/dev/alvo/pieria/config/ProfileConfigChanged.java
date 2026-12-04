package dev.alvo.pieria.config;

import dev.alvo.pieria.config.model.DaemonOverrides;

/**
 * Published after a profile's stored config overrides were written or removed. {@code before} and
 * {@code after} are the stored sparse overrides, so a null section means no override there.
 */
public record ProfileConfigChanged(String profileId, DaemonOverrides before, DaemonOverrides after) {
}
