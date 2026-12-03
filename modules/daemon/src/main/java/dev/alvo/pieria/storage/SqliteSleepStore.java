package dev.alvo.pieria.storage;

import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.sleep.SleepRun;
import dev.alvo.pieria.domain.sleep.SleepStamp;
import dev.alvo.pieria.domain.sleep.SleepTrigger;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** SQL for sleep stamps on memories and the {@code sleep_runs} history, invoked from {@link SqliteMemoryStore}. */
final class SqliteSleepStore {
  private static final int ID_LOOKUP_CHUNK = 500;
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String MEMORY_COLUMNS =
    "id, session_id, type, content, topic_key, supersedes, superseded, payload, embed_text, created_at";
  private static final String RUN_COLUMNS =
    "id, profile_id, trigger_name, task_id, started_at, finished_at, state, limit_applied, memories_slept,"
      + " woke_early, stages, result, error";

  private final JdbcClient jdbc;

  SqliteSleepStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  List<Memory> findUnslept(String profileId, int limit) {
    if (limit <= 0) {
      return List.of();
    }
    return jdbc.sql("SELECT " + MEMORY_COLUMNS + " FROM memories WHERE profile_id = ? AND forgotten = 0"
        + " AND slept_at IS NULL ORDER BY created_at DESC, id LIMIT ?")
      .params(profileId, limit)
      .query((rs, _) -> SqliteMemoryStore.mapMemory(rs))
      .list();
  }

  long countUnslept(String profileId, boolean modelWorkOnly) {
    String filter = modelWorkOnly ? " AND type != ? AND (topic_key IS NULL OR topic_key NOT LIKE 'code:%')" : "";
    var statement = jdbc.sql("SELECT COUNT(*) FROM memories WHERE profile_id = ? AND forgotten = 0"
      + " AND slept_at IS NULL" + filter);
    Long count = (modelWorkOnly ? statement.params(profileId, MemoryType.TASK.wire()) : statement.param(profileId))
      .query(Long.class)
      .single();
    return count == null ? 0L : count;
  }

  int stampSlept(String profileId, Collection<String> memoryIds, Instant sleptAt, String runId) {
    int stamped = 0;
    for (List<String> chunk : chunks(memoryIds)) {
      List<Object> params = new ArrayList<>();
      params.add(sleptAt.toString());
      params.add(runId);
      params.add(profileId);
      params.addAll(chunk);
      stamped += jdbc.sql("UPDATE memories SET slept_at = ?, sleep_run_id = ? WHERE profile_id = ?"
          + " AND slept_at IS NULL AND forgotten = 0 AND id IN (" + placeholders(chunk) + ")")
        .params(params)
        .update();
    }
    return stamped;
  }

  Map<String, SleepStamp> sleepStamps(String profileId, Collection<String> memoryIds) {
    Map<String, SleepStamp> stamps = new LinkedHashMap<>();
    for (List<String> chunk : chunks(memoryIds)) {
      List<Object> params = new ArrayList<>();
      params.add(profileId);
      params.addAll(chunk);
      jdbc.sql("SELECT id, slept_at, sleep_run_id FROM memories WHERE profile_id = ? AND slept_at IS NOT NULL"
          + " AND id IN (" + placeholders(chunk) + ")")
        .params(params)
        .query((rs, _) -> stamps.put(rs.getString("id"),
          new SleepStamp(Instant.parse(rs.getString("slept_at")), rs.getString("sleep_run_id"))))
        .list();
    }
    return stamps;
  }

  void insertSleepRun(SleepRun run) {
    jdbc.sql("INSERT INTO sleep_runs (id, profile_id, trigger_name, task_id, started_at, finished_at, state,"
        + " limit_applied, memories_slept, woke_early, stages, result, error)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
      .params(run.id(), run.profileId(), run.trigger().wire(), run.taskId(), run.startedAt().toString(),
        run.finishedAt() == null ? null : run.finishedAt().toString(), run.state(), run.limitApplied(),
        run.memoriesSlept(), run.wokeEarly() ? 1 : 0, JSON.writeValueAsString(run.stages()), run.result(),
        run.error())
      .update();
  }

  void finishSleepRun(String runId, String state, Instant finishedAt, int memoriesSlept, boolean wokeEarly,
                      String result, String error) {
    jdbc.sql("UPDATE sleep_runs SET state = ?, finished_at = ?, memories_slept = ?, woke_early = ?,"
        + " result = ?, error = ? WHERE id = ?")
      .params(state, finishedAt.toString(), memoriesSlept, wokeEarly ? 1 : 0, result, error, runId)
      .update();
  }

  List<SleepRun> sleepRuns(String profileId, int limit) {
    if (limit <= 0) {
      return List.of();
    }
    return jdbc.sql("SELECT " + RUN_COLUMNS + " FROM sleep_runs WHERE profile_id = ?"
        + " ORDER BY started_at DESC, id DESC LIMIT ?")
      .params(profileId, limit)
      .query((rs, _) -> {
        String finished = rs.getString("finished_at");
        int limitApplied = rs.getInt("limit_applied");
        Integer applied = rs.wasNull() ? null : limitApplied;
        return new SleepRun(rs.getString("id"), rs.getString("profile_id"),
          SleepTrigger.fromWire(rs.getString("trigger_name")), rs.getString("task_id"),
          Instant.parse(rs.getString("started_at")), finished == null ? null : Instant.parse(finished),
          rs.getString("state"), applied, rs.getInt("memories_slept"),
          rs.getInt("woke_early") != 0, stages(rs.getString("stages")), rs.getString("result"),
          rs.getString("error"));
      })
      .list();
  }

  Optional<Instant> lastCompletedSleep(String profileId) {
    return jdbc.sql("SELECT started_at FROM sleep_runs WHERE profile_id = ? AND state = 'succeeded'"
        + " AND woke_early = 0 ORDER BY started_at DESC LIMIT 1")
      .param(profileId)
      .query(String.class)
      .optional()
      .map(Instant::parse);
  }

  int interruptRunningSleepRuns(Instant at) {
    return jdbc.sql("UPDATE sleep_runs SET state = 'interrupted', finished_at = ? WHERE state = 'running'")
      .param(at.toString())
      .update();
  }

  void deleteProfile(String profileId) {
    jdbc.sql("DELETE FROM sleep_runs WHERE profile_id = ?").param(profileId).update();
  }

  private static List<String> stages(String json) {
    List<String> stages = new ArrayList<>();
    for (JsonNode node : JSON.readTree(json == null ? "[]" : json)) {
      stages.add(node.asString());
    }
    return stages;
  }

  /** Splits ids into batches that stay under SQLite's bound-parameter limit; duplicates are dropped. */
  static List<List<String>> chunks(Collection<String> ids) {
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    List<String> distinct = List.copyOf(new LinkedHashSet<>(ids));
    List<List<String>> chunks = new ArrayList<>();
    for (int from = 0; from < distinct.size(); from += ID_LOOKUP_CHUNK) {
      chunks.add(distinct.subList(from, Math.min(distinct.size(), from + ID_LOOKUP_CHUNK)));
    }
    return chunks;
  }

  static String placeholders(List<String> chunk) {
    return String.join(",", Collections.nCopies(chunk.size(), "?"));
  }
}
