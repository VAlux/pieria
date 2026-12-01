package dev.alvo.pieria.api.response;

/**
 * Where a profile stands with sleep. {@code neverSlept} counts every memory that has not slept;
 * {@code neverSleptCounted} only those sleep would spend a model call on, which is what the automatic
 * volume threshold counts. {@code due} says whether the scheduler would sleep the profile now (idle
 * time aside) and {@code notDueReason} why not: {@code auto-off}, {@code running},
 * {@code not-due-interval} or {@code below-min-new}.
 */
public record SleepStatusResponse(long neverSlept, long neverSleptCounted, boolean autoEnabled, int budget,
                                  boolean due, String notDueReason, SleepRunResponse lastRun) {
}
