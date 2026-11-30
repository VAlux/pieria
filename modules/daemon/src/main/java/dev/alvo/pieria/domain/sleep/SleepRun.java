package dev.alvo.pieria.domain.sleep;

import java.time.Instant;
import java.util.List;

/**
 * One row of a profile's sleep history. {@code state} is {@code running}, {@code succeeded},
 * {@code failed}, {@code cancelled} or {@code interrupted}; {@code result} is the run's result JSON.
 * {@code startedAt} is also the {@code slept_at} the run writes onto memories.
 */
public record SleepRun(String id,
                       String profileId,
                       SleepTrigger trigger,
                       String taskId,
                       Instant startedAt,
                       Instant finishedAt,
                       String state,
                       Integer limitApplied,
                       int memoriesSlept,
                       boolean wokeEarly,
                       List<String> stages,
                       String result,
                       String error) {
}
