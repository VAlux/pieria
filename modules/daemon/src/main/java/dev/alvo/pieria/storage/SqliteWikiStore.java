package dev.alvo.pieria.storage;

import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.cluster.ClusterRepository;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.wiki.WikiRepository;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

import static dev.alvo.pieria.wiki.WikiData.*;

/** Transaction-bound SQLite wiki implementation, reached only through MemoryStore. */
final class SqliteWikiStore implements WikiRepository {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};
  private final JdbcClient db;
  private final MemoryStore memories;
  SqliteWikiStore(JdbcClient db, MemoryStore memories) { this.db=db; this.memories=memories; }

  void deleteProfile(String profileId) {
    for (String table : new String[]{"wiki_article_citations","wiki_articles","wiki_outline","wiki_subject_memories","wiki_subjects"})
      db.sql("DELETE FROM "+table+" WHERE profile_id=?").param(profileId).update();
    db.sql("DELETE FROM wiki_fts WHERE profile_id=?").param(profileId).update();
  }

  /** Wiki inputs: own, visible memories that are not clusters, tasks, command logs or code summaries. */
  private static String eligible(String m, TemporalSnapshot s) {
    return inputs(m)+" AND "+SqliteTemporalStore.visible(m,s);
  }
  private static String inputs(String m) {
    return m+".type NOT IN ('cluster','task') AND "+m+".origin_source_id IS NULL"
      +" AND COALESCE(json_extract("+m+".payload,'$.source'),'')<>'trace'"
      +" AND COALESCE("+m+".topic_key,'') NOT LIKE 'code:summary:%'";
  }
  private static String time(Instant t) { return TemporalSnapshot.timestamp(t); }
  private static Instant instant(String s) { return s==null ? null : Instant.parse(s); }
  private static String json(Object value) { return JSON.writeValueAsString(value); }

  @Override public List<EntityStat> entityStats(String p, TemporalSnapshot s) {
    record Row(String id, String name, String type, String memory) {}
    List<Row> rows=db.sql("SELECT DISTINCT e.id,e.name,e.type,m.id FROM edges x"
        +" JOIN entities e ON e.profile_id=x.profile_id AND e.id IN (x.source_entity_id,x.target_entity_id)"
        +" JOIN memories m ON m.profile_id=x.profile_id AND m.id=x.memory_id"
        +" WHERE x.profile_id=? AND x.recorded_sequence<=? AND x.recorded_at<=? AND "+eligible("m",s)+" ORDER BY e.id,m.id")
      .params(p,s.sequence(),time(s.knownAsOf()))
      .query((r,n)->new Row(r.getString(1),r.getString(2),r.getString(3),r.getString(4))).list();
    Map<String,EntityStat> stats=new LinkedHashMap<>();
    for (Row row : rows)
      stats.computeIfAbsent(row.id(), id->new EntityStat(id,row.name(),row.type(),new LinkedHashSet<>())).memoryIds().add(row.memory());
    return List.copyOf(stats.values());
  }

  private record Head(String id, String title, int revision, String state) {}
  @Override public List<ClusterStat> clusterStats(String p, TemporalSnapshot s) {
    // The latest structure revision of each cluster recorded by the snapshot's watermark.
    Map<String,Head> active=new TreeMap<>();
    db.sql("""
      SELECT id,title,revision,state FROM (
        SELECT c.id,r.title,r.revision,r.state,
          ROW_NUMBER() OVER (PARTITION BY c.id ORDER BY r.revision DESC) AS n
        FROM clusters c JOIN cluster_structure_revisions r ON r.cluster_id=c.id
        WHERE c.profile_id=? AND r.recorded_sequence<=? AND r.recorded_at<=?
      ) WHERE n=1
      """).params(p,s.sequence(),time(s.knownAsOf()))
      .query((r,n)->new Head(r.getString(1),r.getString(2),r.getInt(3),r.getString(4))).list()
      .stream().filter(h->h.state().equals("active")).forEach(h->active.put(h.id(),h));
    Map<String,Set<String>> originals=new LinkedHashMap<>();
    for (Head head : active.values()) {
      Set<String> found=new TreeSet<>();
      collectOriginals(head.id(),active,found,new HashSet<>());
      originals.put(head.id(),found);
    }
    Set<String> visible=new HashSet<>(db.sql("SELECT m.id FROM memories m WHERE m.profile_id=? AND m.id IN (SELECT value FROM json_each(?)) AND "+eligible("m",s))
      .params(p,json(originals.values().stream().flatMap(Set::stream).distinct().toList())).query(String.class).list());
    List<ClusterStat> stats=new ArrayList<>();
    for (Head head : active.values()) {
      Set<String> members=new TreeSet<>(originals.get(head.id()));
      members.retainAll(visible);
      String synthesis=memories.readClusters(c->c.synthesis(p,head.id(),s)).map(ClusterRepository.Synthesis::id).orElse(null);
      stats.add(new ClusterStat(head.id(),head.title(),synthesis,members));
    }
    return stats;
  }
  private void collectOriginals(String id, Map<String,Head> active, Set<String> found, Set<String> visited) {
    Head head=active.get(id);
    if (head==null || !visited.add(id)) return;
    db.sql("SELECT child_kind,child_id FROM cluster_memberships WHERE cluster_id=? AND revision=?").params(id,head.revision())
      .query((r,n)->Map.entry(r.getString(1),r.getString(2))).list().forEach(child -> {
        if (child.getKey().equals("memory")) found.add(child.getValue());
        else collectOriginals(child.getValue(),active,found,visited);
      });
  }

  private Subject subject(ResultSet r, Map<String,Set<String>> members) throws SQLException {
    String id=r.getString("id");
    return new Subject(id,Kind.valueOf(r.getString("kind").toUpperCase(Locale.ROOT)),r.getString("title"),
      JSON.readValue(r.getString("aliases"),STRINGS),r.getString("entity_type"),JSON.readValue(r.getString("entity_ids"),STRINGS),
      JSON.readValue(r.getString("cluster_ids"),STRINGS),JSON.readValue(r.getString("synthesis_ids"),STRINGS),
      members.getOrDefault(id,new LinkedHashSet<>()),r.getInt("support"),r.getDouble("centrality"),
      State.valueOf(r.getString("state").toUpperCase(Locale.ROOT)),r.getString("parent_id"),r.getString("signature"));
  }
  private Map<String,Set<String>> members(String p, String subjectId) {
    Map<String,Set<String>> members=new HashMap<>();
    db.sql("SELECT subject_id,memory_id FROM wiki_subject_memories WHERE profile_id=? AND (? IS NULL OR subject_id=?) ORDER BY memory_id")
      .params(p,subjectId,subjectId).query((r,n)->Map.entry(r.getString(1),r.getString(2))).list()
      .forEach(e->members.computeIfAbsent(e.getKey(),k->new LinkedHashSet<>()).add(e.getValue()));
    return members;
  }
  @Override public List<Subject> subjects(String p) {
    Map<String,Set<String>> members=members(p,null);
    return db.sql("SELECT * FROM wiki_subjects WHERE profile_id=? ORDER BY centrality DESC,id").param(p)
      .query((r,n)->subject(r,members)).list();
  }
  @Override public Optional<Subject> subject(String p, String id) {
    Map<String,Set<String>> members=members(p,id);
    return db.sql("SELECT * FROM wiki_subjects WHERE profile_id=? AND id=?").params(p,id).query((r,n)->subject(r,members)).optional();
  }
  @Override public void replaceSubjects(String p, List<Subject> subjects, Instant resolvedAt) {
    for (String table : new String[]{"wiki_subjects","wiki_subject_memories","wiki_fts"})
      db.sql("DELETE FROM "+table+" WHERE profile_id=?").param(p).update();
    for (Subject s : subjects) {
      db.sql("INSERT INTO wiki_subjects(profile_id,id,kind,title,aliases,entity_type,entity_ids,cluster_ids,synthesis_ids,"
          +"support,centrality,state,parent_id,signature,resolved_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
        .params(p,s.id(),s.kind().wire(),s.title(),json(s.aliases()),s.entityType(),json(s.entityIds()),json(s.clusterIds()),
          json(s.synthesisIds()),s.support(),s.centrality(),s.state().wire(),s.parentId(),s.signature(),time(resolvedAt)).update();
      for (String memory : s.memoryIds())
        db.sql("INSERT INTO wiki_subject_memories(profile_id,subject_id,memory_id) VALUES(?,?,?)").params(p,s.id(),memory).update();
      db.sql("INSERT INTO wiki_fts(title,aliases,profile_id,subject_id) VALUES(?,?,?,?)")
        .params(s.title(),String.join("\n",s.aliases()),p,s.id()).update();
    }
  }
  @Override public Instant resolvedAt(String p) {
    return db.sql("SELECT resolved_at FROM wiki_subjects WHERE profile_id=? ORDER BY resolved_at DESC LIMIT 1").param(p)
      .query(String.class).optional().map(Instant::parse).orElse(null);
  }

  /** The big-slot member that wrote an outline or article; null when none did. */
  private static ServedBy generatedBy(ResultSet r) throws SQLException {
    String role=r.getString("generated_role");
    return role==null ? null : new ServedBy(Slot.BIG,SlotRole.fromWire(role),r.getString("generated_provider"),r.getString("generated_model"));
  }
  private static Object[] provenance(ServedBy by) {
    return by==null ? new Object[]{null,null,null} : new Object[]{by.role().wire(),by.providerName(),by.model()};
  }

  @Override public Optional<Outline> outline(String p) {
    return db.sql("SELECT * FROM wiki_outline WHERE profile_id=?").param(p).query((r,n)->new Outline(
        JSON.readValue(r.getString("body"),new TypeReference<List<Section>>() {}),
        new LinkedHashSet<>(JSON.readValue(r.getString("page_ids"),STRINGS)),r.getString("source"),generatedBy(r),
        instant(r.getString("created_at")))).optional();
  }
  @Override public void saveOutline(String p, Outline o) {
    db.sql("INSERT OR REPLACE INTO wiki_outline(profile_id,body,page_ids,source,generated_role,generated_provider,generated_model,created_at)"
        +" VALUES(?,?,?,?,?,?,?,?)")
      .params(p,json(o.sections()),json(new TreeSet<>(o.pageIds())),o.source()).params(provenance(o.generatedBy()))
      .param(time(o.createdAt())).update();
  }

  @Override public Optional<Article> currentArticle(String p, String subjectId) {
    return db.sql("SELECT * FROM wiki_articles WHERE profile_id=? AND subject_id=? ORDER BY created_at DESC,rowid DESC LIMIT 1")
      .params(p,subjectId).query((r,n)->r.getBoolean("suppressed") ? Optional.<Article>empty() : Optional.of(new Article(r.getString("id"),
        r.getString("subject_id"),r.getString("body"),JSON.readValue(r.getString("evidence"),new TypeReference<List<EvidenceItem>>() {}),
        r.getString("subject_signature"),generatedBy(r),instant(r.getString("created_at")))))
      .optional().flatMap(article->article);
  }
  @Override public void saveArticle(String p, Article a) {
    db.sql("INSERT INTO wiki_articles(profile_id,id,subject_id,body,evidence,subject_signature,generated_role,generated_provider,"
        +"generated_model,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)")
      .params(p,a.id(),a.subjectId(),a.body(),json(a.evidence()),a.subjectSignature()).params(provenance(a.generatedBy()))
      .param(time(a.createdAt())).update();
    for (EvidenceItem item : a.evidence())
      if (item.memoryId()!=null)
        db.sql("INSERT OR IGNORE INTO wiki_article_citations(profile_id,article_id,memory_id) VALUES(?,?,?)").params(p,a.id(),item.memoryId()).update();
    // Evidence gathered before a forget is written after it: the trigger has already fired, so suppress here.
    db.sql("UPDATE wiki_articles SET suppressed=1,body='',evidence='[]' WHERE profile_id=? AND id=? AND EXISTS (SELECT 1 FROM"
        +" wiki_article_citations c JOIN memories m ON m.id=c.memory_id WHERE c.profile_id=? AND c.article_id=? AND m.forgotten=1)")
      .params(p,a.id(),p,a.id()).update();
  }

  @Override public List<String> searchSubjects(String p, String ftsMatch, int limit) {
    return db.sql("SELECT subject_id FROM wiki_fts WHERE wiki_fts MATCH ? AND profile_id=? ORDER BY rank LIMIT ?")
      .params(ftsMatch,p,limit).query(String.class).list();
  }
  @Override public Map<String,List<String>> subjectsForMemories(String p, Collection<String> memoryIds) {
    Map<String,List<String>> subjects=new LinkedHashMap<>();
    if (memoryIds.isEmpty()) return subjects;
    db.sql("SELECT memory_id,subject_id FROM wiki_subject_memories WHERE profile_id=? AND memory_id IN (SELECT value FROM json_each(?))"
        +" ORDER BY memory_id,subject_id")
      .params(p,json(List.copyOf(memoryIds))).query((r,n)->Map.entry(r.getString(1),r.getString(2))).list()
      .forEach(e->subjects.computeIfAbsent(e.getKey(),k->new ArrayList<>()).add(e.getValue()));
    return subjects;
  }

  @Override public List<PastValue> pastValues(String p, String memoryId, TemporalSnapshot s, int limit) {
    if (limit<=0) return List.of();
    // Peers in the memory's fact group that are no longer valid at the snapshot and were never forgotten.
    record Peer(String id, String content, String type) {}
    List<Peer> peers=db.sql("SELECT m.id,m.content,m.type FROM memories m WHERE m.profile_id=? AND m.id<>? AND m.forgotten=0 AND "+inputs("m")
        +" AND NOT ("+SqliteTemporalStore.visible("m",s)+") AND m.id IN (SELECT r.memory_id FROM memory_assertions a"
        +" JOIN assertion_revisions r ON r.assertion_id=a.id WHERE a.profile_id=? AND a.fact_group IN (SELECT a2.fact_group FROM"
        +" memory_assertions a2 JOIN assertion_revisions r2 ON r2.assertion_id=a2.id WHERE a2.profile_id=? AND r2.memory_id=?))")
      .params(p,memoryId,p,p,memoryId).query((r,n)->new Peer(r.getString(1),r.getString(2),r.getString(3))).list();
    SqliteTemporalStore temporal=new SqliteTemporalStore(db);
    List<PastValue> past=new ArrayList<>();
    for (Peer peer : peers) {
      List<TemporalValidity> ended=temporal.ended(peer.id(),s);
      if (!ended.isEmpty()) past.add(new PastValue(peer.id(),peer.content(),peer.type(),ended));
    }
    Comparator<PastValue> newestEnded=Comparator.comparing(v->v.validity().stream().map(TemporalValidity::validTo).max(Comparator.naturalOrder()).orElseThrow());
    past.sort(newestEnded.reversed().thenComparing(PastValue::memoryId));
    return List.copyOf(past.subList(0,Math.min(limit,past.size())));
  }

  @Override public List<VisibleMemory> visible(String p, Collection<String> memoryIds, TemporalSnapshot s) {
    if (memoryIds.isEmpty()) return List.of();
    List<Memory> found=db.sql("SELECT m.id,m.session_id,m.type,m.content,m.topic_key,m.supersedes,m.superseded,m.payload,m.embed_text,"
        +"m.created_at FROM memories m WHERE m.profile_id=? AND m.id IN (SELECT value FROM json_each(?)) AND "+eligible("m",s)+" ORDER BY m.id")
      .params(p,json(List.copyOf(memoryIds))).query((r,n)->SqliteMemoryStore.mapMemory(r)).list();
    SqliteTemporalStore temporal=new SqliteTemporalStore(db);
    return found.stream().map(m->new VisibleMemory(m,temporal.selected(m.id(),s))).toList();
  }
}
