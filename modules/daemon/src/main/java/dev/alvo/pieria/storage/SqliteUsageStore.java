package dev.alvo.pieria.storage;

import dev.alvo.pieria.api.response.UsageResponse.Counts;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static dev.alvo.pieria.domain.temporal.TemporalSnapshot.timestamp;

/** SQL for usage events. Nothing here is read by retrieval, a prompt or an export. */
@Component
public class SqliteUsageStore {
  /** Days kept, counting today. */
  public static final int KEPT_DAYS = 30;

  /** One signal of one run about one revision. The three flags describe a delivery and are false otherwise. */
  public record Event(String profileId, String run, String revisionId, String signal, String actor, String memoryId, String client,
                      boolean complete, boolean mentions, boolean applies) {
  }

  /** @param type the memory's type, on which its visibility can depend */
  public record Row(String day, String client, String actor, String memoryId, String revisionId, String type, String content,
                    boolean current, Counts counts) {
  }

  private final JdbcClient jdbc;

  public SqliteUsageStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public void start(String profileId, Instant now) {
    jdbc.sql("INSERT OR IGNORE INTO usage_collection(profile_id, started_at) SELECT id, ? FROM profiles WHERE id = ?")
      .params(timestamp(now), profileId).update();
  }

  /** Ends collection and removes everything collected. */
  public void stop(String profileId) {
    jdbc.sql("DELETE FROM usage_collection WHERE profile_id = ?").param(profileId).update();
    jdbc.sql("DELETE FROM usage_events WHERE profile_id = ?").param(profileId).update();
  }

  public Instant startedAt(String profileId) {
    return jdbc.sql("SELECT started_at FROM usage_collection WHERE profile_id = ?").param(profileId).query(String.class)
      .optional().map(Instant::parse).orElse(null);
  }

  /** Stores nothing for a space that does not collect or a memory that was forgotten meanwhile. */
  public void record(Event e, Instant now) {
    jdbc.sql("""
        INSERT INTO usage_events(profile_id, run, revision_id, signal, actor, memory_id, day, client, complete, mentions, applies,
          after_delivery)
        SELECT c.profile_id, ?1, ?2, ?3, ?4, m.id, COALESCE(d.day, ?5), ?6, ?7, ?8, ?9, d.day IS NOT NULL AND ?3 <> 'delivered'
        FROM usage_collection c JOIN memories m ON m.id = ?10 AND m.profile_id = c.profile_id AND m.forgotten = 0
        LEFT JOIN usage_events d ON d.profile_id = c.profile_id AND d.run = ?1 AND d.revision_id = ?2 AND d.signal = 'delivered'
          AND d.actor = ?4
        WHERE c.profile_id = ?11
        ON CONFLICT(profile_id, run, revision_id, signal, actor) DO UPDATE SET complete = MAX(complete, excluded.complete),
          mentions = MAX(mentions, excluded.mentions), applies = MAX(applies, excluded.applies),
          after_delivery = MAX(after_delivery, excluded.after_delivery)""")
      .params(e.run, e.revisionId, e.signal, e.actor, day(now, 0), e.client, bit(e.complete), bit(e.mentions), bit(e.applies),
        e.memoryId, e.profileId).update();
  }

  public List<Row> rows(String profileId, int days, Instant now) {
    String follow = " ON %1$s.profile_id = d.profile_id AND %1$s.run = d.run AND %1$s.revision_id = d.revision_id AND %1$s.actor = d.actor AND %1$s.signal = ";
    String columns = "SELECT d.day, d.client, d.actor, d.memory_id, d.revision_id, x.type, x.content,"
      + " EXISTS (SELECT 1 FROM assertion_revisions r WHERE r.id = d.revision_id AND r.to_sequence IS NULL AND r.invalidated = 0) AS current, ";
    String from = " FROM usage_events d JOIN memories x ON x.id = d.memory_id AND x.forgotten = 0 ";
    String where = " WHERE d.profile_id = ? AND d.day >= ? AND ";
    String group = " GROUP BY d.day, d.client, d.actor, d.memory_id, d.revision_id";
    String since = day(now, days - 1);
    List<Row> rows = new ArrayList<>(jdbc.sql(columns
        + "COUNT(*) n, SUM(1 - d.complete) partial, COUNT(o.run) opened, SUM(d.mentions) can_mention, SUM(d.mentions AND m.run IS NOT NULL) mentioned,"
        + " SUM(d.applies) can_apply, SUM(d.applies AND a.run IS NOT NULL) applied" + from
        + "LEFT JOIN usage_events o" + follow.formatted("o") + "'opened' AND o.after_delivery = 1 "
        + "LEFT JOIN usage_events m" + follow.formatted("m") + "'mentioned' "
        + "LEFT JOIN usage_events a" + follow.formatted("a") + "'applied'" + where + "d.signal = 'delivered'" + group)
      .params(profileId, since).query((rs, _) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
        rs.getString(6), rs.getString(7), rs.getBoolean(8), new Counts(rs.getInt("n"), rs.getInt("partial"), rs.getInt("opened"),
        rs.getInt("can_mention"), rs.getInt("mentioned"), rs.getInt("can_apply"), rs.getInt("applied"), 0))).list());
    rows.addAll(jdbc.sql(columns + "COUNT(*) n" + from + where + "d.signal = 'opened' AND d.after_delivery = 0" + group)
      .params(profileId, since).query((rs, _) -> new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
        rs.getString(6), rs.getString(7), rs.getBoolean(8), new Counts(0, 0, 0, 0, 0, 0, 0, rs.getInt("n")))).list());
    return rows;
  }

  public void expire(Instant now) {
    jdbc.sql("DELETE FROM usage_events WHERE day < ?").param(day(now, KEPT_DAYS - 1)).update();
  }

  void forget(String memoryId) {
    jdbc.sql("DELETE FROM usage_events WHERE memory_id = ?").param(memoryId).update();
  }

  private static String day(Instant now, int back) {
    return LocalDate.ofInstant(now, ZoneOffset.UTC).minusDays(back).toString();
  }

  private static int bit(boolean value) {
    return value ? 1 : 0;
  }
}
