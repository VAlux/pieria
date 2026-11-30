package dev.alvo.pieria.domain.sleep;

import java.time.Instant;

/** When a memory last slept and which run settled it. */
public record SleepStamp(Instant sleptAt, String runId) {
}
