package dev.alvo.pieria.api.response;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;

/**
 * One row of a profile's sleep history. {@code state} is {@code running}, {@code succeeded},
 * {@code failed}, {@code cancelled} or {@code interrupted}; {@code result} is the run's
 * {@link SleepResult} as JSON, or null while the run has none; {@code stages} lists the stages the
 * run was set to perform.
 */
public record SleepRunResponse(String id, String trigger, String taskId, Instant startedAt, Instant finishedAt,
                               String state, Integer limitApplied, int memoriesSlept, boolean wokeEarly,
                               List<String> stages, JsonNode result, String error) {
}
