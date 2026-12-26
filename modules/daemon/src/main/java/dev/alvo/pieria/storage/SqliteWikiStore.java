package dev.alvo.pieria.storage;

import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.cluster.ClusterRepository;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.wiki.WikiArticleWriter;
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
    for (String table : new String[]{"wiki_article_citations","wiki_article_disputes","wiki_articles","wiki_outline","wiki_subject_memories","wiki_subjects","wiki_curation"})
      db.sql("DELETE FROM "+table+" WHERE profile_id=?").param(profileId).update();
    db.sql("DELETE FROM wiki_fts WHERE profile_id=?").param(profileId).update();
  }

  /** Wiki inputs: own, visible memories that are not clusters, tasks, command logs or code summaries. */
  private static String eligible(String m, TemporalSnapshot s) {
    return inputs(m)+" AND "+SqliteTemporalStore.visible(m,s);
  }
  private static String inputs(String m) {
    return m+".type NOT IN ('cluster','task') AND "+SynthesisEligibility.origin(m)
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
    return new Subject(id,Kind.valueOf(r.getString("kind").toUpperCase(Locale.ROOT)),r.getString("title"),r.getString("name"),
      JSON.readValue(r.getString("aliases"),STRINGS),r.getString("entity_type"),JSON.readValue(r.getString("entity_ids"),STRINGS),
      JSON.readValue(r.getString("cluster_ids"),STRINGS),JSON.readValue(r.getString("synthesis_ids"),STRINGS),
      members.getOrDefault(id,new LinkedHashSet<>()),r.getInt("support"),r.getDouble("prior"),r.getInt("places"),r.getDouble("share"),
      State.valueOf(r.getString("state").toUpperCase(Locale.ROOT)),r.getString("parent_id"),r.getString("signature"));
  }
  /** The subjects matching {@code where} (over {@code s}), with their memories, by prior descending, then id. */
  private List<Subject> select(String where, Object... params) {
    Map<String,Set<String>> members=new HashMap<>();
    db.sql("SELECT m.subject_id,m.memory_id FROM wiki_subject_memories m JOIN wiki_subjects s ON s.profile_id=m.profile_id"
        +" AND s.id=m.subject_id WHERE "+where+" ORDER BY m.memory_id")
      .params(params).query((r,n)->Map.entry(r.getString(1),r.getString(2))).list()
      .forEach(e->members.computeIfAbsent(e.getKey(),k->new LinkedHashSet<>()).add(e.getValue()));
    return db.sql("SELECT * FROM wiki_subjects s WHERE "+where+" ORDER BY s.prior DESC,s.id").params(params)
      .query((r,n)->subject(r,members)).list();
  }
  @Override public List<Subject> subjects(String p) {
    return select("s.profile_id=?",p);
  }
  @Override public Optional<Subject> subject(String p, String id) {
    return select("s.profile_id=? AND s.id=?",p,id).stream().findFirst();
  }
  @Override public List<Subject> pages(String p) {
    return select("s.profile_id=? AND s.state=?",p,State.PAGE.wire());
  }
  @Override public Map<String,String> pageSignatures(String p) {
    Map<String,String> out=new LinkedHashMap<>();
    db.sql("SELECT id,signature FROM wiki_subjects WHERE profile_id=? AND state=? ORDER BY prior DESC,id")
      .params(p,State.PAGE.wire()).query((r,n)->Map.entry(r.getString(1),r.getString(2))).list()
      .forEach(e->out.put(e.getKey(),e.getValue()));
    return out;
  }
  @Override public Map<State,Integer> stateCounts(String p) {
    Map<State,Integer> out=new EnumMap<>(State.class);
    db.sql("SELECT state,COUNT(*) FROM wiki_subjects WHERE profile_id=? GROUP BY state").param(p)
      .query((r,n)->Map.entry(State.valueOf(r.getString(1).toUpperCase(Locale.ROOT)),r.getInt(2))).list()
      .forEach(e->out.put(e.getKey(),e.getValue()));
    return out;
  }
  @Override public List<Subject> glossary(String p, String parentId) {
    return select("s.profile_id=? AND s.state=? AND s.parent_id=?",p,State.GLOSSARY.wire(),parentId);
  }

  /** Rows per multi-row INSERT; 18 columns a row stays far below SQLite's 32766 bound parameters. */
  private static final int CHUNK=500;
  private void insert(String table, String columns, List<Object[]> rows) {
    for (int from=0; from<rows.size(); from+=CHUNK) {
      List<Object[]> part=rows.subList(from,Math.min(rows.size(),from+CHUNK));
      int width=part.getFirst().length;
      String row="("+"?,".repeat(width-1)+"?)";
      List<Object> params=new ArrayList<>(part.size()*width);
      part.forEach(r->params.addAll(Arrays.asList(r)));
      db.sql("INSERT INTO "+table+"("+columns+") VALUES "+String.join(",",Collections.nCopies(part.size(),row)))
        .params(params).update();
    }
  }
  @Override public void replaceSubjects(String p, List<Subject> subjects, Instant resolvedAt) {
    Map<String,Subject> stored=new HashMap<>();
    subjects(p).forEach(s->stored.put(s.id(),s));
    boolean unchanged=stored.size()==subjects.size() && subjects.stream().allMatch(s->s.equals(stored.get(s.id())));
    if (unchanged) {
      db.sql("UPDATE wiki_subjects SET resolved_at=? WHERE profile_id=?").params(time(resolvedAt),p).update();
    } else {
      for (String table : new String[]{"wiki_subjects","wiki_subject_memories","wiki_fts"})
        db.sql("DELETE FROM "+table+" WHERE profile_id=?").param(p).update();
      List<Object[]> rows=new ArrayList<>(), memberships=new ArrayList<>(), fts=new ArrayList<>();
      for (Subject s : subjects) {
        rows.add(new Object[]{p,s.id(),s.kind().wire(),s.title(),s.name(),json(s.aliases()),s.entityType(),json(s.entityIds()),
          json(s.clusterIds()),json(s.synthesisIds()),s.support(),s.prior(),s.places(),s.share(),s.state().wire(),s.parentId(),s.signature(),
          time(resolvedAt)});
        for (String memory : s.memoryIds()) memberships.add(new Object[]{p,s.id(),memory});
        fts.add(new Object[]{s.title(),String.join("\n",s.aliases()),p,s.id()});
      }
      insert("wiki_subjects","profile_id,id,kind,title,name,aliases,entity_type,entity_ids,cluster_ids,synthesis_ids,"
        +"support,prior,places,share,state,parent_id,signature,resolved_at",rows);
      insert("wiki_subject_memories","profile_id,subject_id,memory_id",memberships);
      insert("wiki_fts","title,aliases,profile_id,subject_id",fts);
    }
    // An article whose subject vanished can never be shown again; Home has no subject row.
    String orphans="SELECT a.id FROM wiki_articles a WHERE a.profile_id=? AND a.subject_id<>? AND NOT EXISTS"
      +" (SELECT 1 FROM wiki_subjects s WHERE s.profile_id=a.profile_id AND s.id=a.subject_id)";
    for (String table : new String[]{"wiki_article_citations","wiki_article_disputes"})
      db.sql("DELETE FROM "+table+" WHERE profile_id=? AND article_id IN ("+orphans+")").params(p,p,WikiArticleWriter.HOME).update();
    db.sql("DELETE FROM wiki_articles WHERE profile_id=? AND id IN ("+orphans+")").params(p,p,WikiArticleWriter.HOME).update();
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
      .optional().flatMap(article->article)
      .filter(a->new SqliteDisputeStore(db).allOpen(statedDisputes(p).getOrDefault(a.id(),Set.of()),null,SqliteWikiStore::inputs));
  }
  /** The dispute versions each of the profile's articles states, by article id; an article stating none is absent. */
  private Map<String,Set<String>> statedDisputes(String p) {
    Map<String,Set<String>> stated=new HashMap<>();
    db.sql("SELECT article_id,version_id FROM wiki_article_disputes WHERE profile_id=?").param(p)
      .query((r,n)->Map.entry(r.getString(1),r.getString(2))).list()
      .forEach(e->stated.computeIfAbsent(e.getKey(),k->new HashSet<>()).add(e.getValue()));
    return stated;
  }
  private List<String> consulted(String p, String articleId) {
    return db.sql("SELECT memory_id FROM wiki_article_citations WHERE profile_id=? AND article_id=? ORDER BY memory_id")
      .params(p,articleId).query(String.class).list();
  }
  @Override public List<Dispute> disputes(String p, Collection<String> memoryIds, TemporalSnapshot s) {
    return new SqliteDisputeStore(db).open(memoryIds,s,SqliteWikiStore::inputs);
  }
  @Override public List<Dispute.Notice> articleDisputes(String p, String articleId) {
    List<String> consulted=consulted(p,articleId);
    return disputes(p,consulted,null).stream()
      .map(d->new Dispute.Notice(d,consulted.stream().filter(d::touches).toList())).toList();
  }
  @Override public Map<String,ArticleHead> articleHeads(String p) {
    Map<String,ArticleHead> heads=new HashMap<>();
    Map<String,Set<String>> stated=statedDisputes(p);
    boolean compare=!stated.isEmpty() || db.sql("SELECT EXISTS(SELECT 1 FROM disputes WHERE profile_id=?)").param(p).query(Boolean.class).single();
    db.sql("""
      SELECT id,subject_id,subject_signature,suppressed,generated_role,generated_provider,generated_model FROM (
        SELECT a.*,ROW_NUMBER() OVER (PARTITION BY a.subject_id ORDER BY a.created_at DESC,a.rowid DESC) AS n
        FROM wiki_articles a WHERE a.profile_id=?
      ) WHERE n=1
      """).param(p).query((r,n)->{
        Set<String> written=stated.getOrDefault(r.getString("id"),Set.of());
        Set<String> open=new HashSet<>();
        if (compare) disputes(p,consulted(p,r.getString("id")),null).forEach(d->open.add(d.version().id()));
        // Every stated dispute has both sides among the consulted memories, so an open one is always in this set.
        return Map.entry(r.getString("subject_id"),new ArticleHead(r.getString("subject_signature"),
          r.getBoolean("suppressed") || !open.containsAll(written),!open.equals(written),generatedBy(r)));
      }).list().forEach(e->heads.put(e.getKey(),e.getValue()));
    return heads;
  }
  @Override public void saveArticle(String p, Article a, Collection<String> consulted, Collection<String> disputeVersions) {
    db.sql("INSERT INTO wiki_articles(profile_id,id,subject_id,body,evidence,subject_signature,generated_role,generated_provider,"
        +"generated_model,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)")
      .params(p,a.id(),a.subjectId(),a.body(),json(a.evidence()),a.subjectSignature()).params(provenance(a.generatedBy()))
      .param(time(a.createdAt())).update();
    Set<String> memories=new TreeSet<>(consulted);
    a.evidence().stream().map(EvidenceItem::memoryId).filter(Objects::nonNull).forEach(memories::add);
    insert("wiki_article_citations","profile_id,article_id,memory_id",memories.stream().map(m->new Object[]{p,a.id(),m}).toList());
    insert("wiki_article_disputes","profile_id,article_id,version_id",
      new TreeSet<>(disputeVersions).stream().map(v->new Object[]{p,a.id(),v}).toList());
    // A subject keeps only its newest article; the older ones, their citations and their disputes go.
    String older="SELECT id FROM wiki_articles WHERE profile_id=? AND subject_id=? AND id<>(SELECT id FROM wiki_articles"
      +" WHERE profile_id=? AND subject_id=? ORDER BY created_at DESC,rowid DESC LIMIT 1)";
    for (String table : new String[]{"wiki_article_citations","wiki_article_disputes"})
      db.sql("DELETE FROM "+table+" WHERE profile_id=? AND article_id IN ("+older+")")
        .params(p,p,a.subjectId(),p,a.subjectId()).update();
    db.sql("DELETE FROM wiki_articles WHERE profile_id=? AND id IN ("+older+")").params(p,p,a.subjectId(),p,a.subjectId()).update();
    // Evidence gathered before a forget is written after it: the trigger has already fired, so suppress here.
    db.sql("UPDATE wiki_articles SET suppressed=1,body='',evidence='[]' WHERE profile_id=? AND id=? AND EXISTS (SELECT 1 FROM"
        +" wiki_article_citations c JOIN memories m ON m.id=c.memory_id WHERE c.profile_id=? AND c.article_id=? AND m.forgotten=1)")
      .params(p,a.id(),p,a.id()).update();
  }

  @Override public List<String> searchSubjects(String p, String ftsMatch, int limit) {
    return db.sql("SELECT subject_id FROM wiki_fts WHERE wiki_fts MATCH ? AND profile_id=? ORDER BY rank LIMIT ?")
      .params(ftsMatch,p,limit).query(String.class).list();
  }
  @Override public Map<String,String> sessions(String p, Collection<String> memoryIds) {
    Map<String,String> sessions=new HashMap<>();
    if (memoryIds.isEmpty()) return sessions;
    db.sql("SELECT id,session_id FROM memories WHERE profile_id=? AND session_id IS NOT NULL AND id IN (SELECT value FROM json_each(?))")
      .params(p,json(List.copyOf(memoryIds))).query((r,n)->Map.entry(r.getString(1),r.getString(2))).list()
      .forEach(e->sessions.put(e.getKey(),e.getValue()));
    return sessions;
  }
  @Override public int eligibleMemoryCount(String p, TemporalSnapshot s) {
    return db.sql("SELECT COUNT(*) FROM memories m WHERE m.profile_id=? AND "+eligible("m",s)).param(p).query(Integer.class).single();
  }
  @Override public List<String> profileSampleIds(String p, TemporalSnapshot s, int n) {
    if (n<=0) return List.of();
    List<String> ids=db.sql("SELECT m.id FROM memories m WHERE m.profile_id=? AND "+eligible("m",s)+" ORDER BY m.id")
      .param(p).query(String.class).list();
    int step=Math.max(1,(ids.size()+n-1)/n);
    List<String> picked=new ArrayList<>();
    for (int i=0;i<ids.size()&&picked.size()<n;i+=step) picked.add(ids.get(i));
    return picked;
  }
  @Override public Map<String,Instant> createdAt(String p, Collection<String> ids) {
    Map<String,Instant> found=new HashMap<>();
    if (ids.isEmpty()) return found;
    db.sql("SELECT id,created_at FROM memories WHERE profile_id=? AND id IN (SELECT value FROM json_each(?))")
      .params(p,json(List.copyOf(ids))).query((r,n)->Map.entry(r.getString(1),instant(r.getString(2)))).list()
      .forEach(e->found.put(e.getKey(),e.getValue()));
    return found;
  }
  @Override public Map<String,SampleMemory> sampleMemories(String p, Collection<String> ids) {
    Map<String,SampleMemory> found=new LinkedHashMap<>();
    if (ids.isEmpty()) return found;
    db.sql("SELECT id,content,created_at,payload FROM memories WHERE profile_id=? AND id IN (SELECT value FROM json_each(?)) ORDER BY id")
      .params(p,json(List.copyOf(ids))).query((r,n)->new SampleMemory(r.getString(1),r.getString(2),instant(r.getString(3)),
        MemoryOrigins.parse(r.getString(4)).map(o->o.renderLabel()).orElse(null))).list()
      .forEach(m->found.put(m.id(),m));
    return found;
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

  @Override public Set<String> synthesisSources(String p) {
    return SynthesisEligibility.enabledSources(db,p);
  }

  @Override public List<PastValue> pastValues(String p, String memoryId, TemporalSnapshot s, int limit) {
    if (limit<=0) return List.of();
    // Peers in the memory's fact group that are no longer valid at the snapshot and were never forgotten.
    record Peer(String id, String content, String type, String payload) {}
    List<Peer> peers=db.sql("SELECT m.id,m.content,m.type,m.payload FROM memories m WHERE m.profile_id=? AND m.id<>? AND m.forgotten=0 AND "+inputs("m")
        +" AND NOT ("+SqliteTemporalStore.visible("m",s)+") AND m.id IN (SELECT r.memory_id FROM memory_assertions a"
        +" JOIN assertion_revisions r ON r.assertion_id=a.id WHERE a.profile_id=? AND a.fact_group IN (SELECT a2.fact_group FROM"
        +" memory_assertions a2 JOIN assertion_revisions r2 ON r2.assertion_id=a2.id WHERE a2.profile_id=? AND r2.memory_id=?))")
      .params(p,memoryId,p,p,memoryId).query((r,n)->new Peer(r.getString(1),r.getString(2),r.getString(3),r.getString(4))).list();
    SqliteTemporalStore temporal=new SqliteTemporalStore(db);
    List<PastValue> past=new ArrayList<>();
    for (Peer peer : peers) {
      List<TemporalValidity> ended=temporal.ended(peer.id(),s);
      if (!ended.isEmpty()) past.add(new PastValue(peer.id(),peer.content(),peer.type(),ended,
        MemoryOrigins.parse(peer.payload()).orElse(null)));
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

  @Override public Map<String, Decision> decisions(String p) {
    Map<String, Decision> out=new LinkedHashMap<>();
    db.sql("SELECT * FROM wiki_curation WHERE profile_id=? ORDER BY subject_id").param(p).query((r,n)->new Decision(
        r.getString("subject_id"),r.getString("action"),r.getString("title"),r.getString("into_id"),r.getString("reason"),
        r.getInt("support"),r.getString("names_hash"),instant(r.getString("decided_at")),generatedBy(r)))
      .list().forEach(d->out.put(d.subjectId(),d));
    return out;
  }
  @Override public void saveDecisions(String p, List<Decision> decisions) {
    for (Decision d : decisions)
      db.sql("INSERT OR REPLACE INTO wiki_curation(profile_id,subject_id,action,title,into_id,reason,support,names_hash,decided_at,"
          +"generated_role,generated_provider,generated_model) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")
        .params(p,d.subjectId(),d.action(),d.title(),d.intoId(),d.reason(),d.support(),d.namesHash(),time(d.decidedAt()))
        .params(provenance(d.generatedBy())).update();
  }
  @Override public void keepDecisions(String p, Set<String> subjectIds) {
    db.sql("DELETE FROM wiki_curation WHERE profile_id=? AND subject_id NOT IN (SELECT value FROM json_each(?))")
      .params(p,json(new TreeSet<>(subjectIds))).update();
  }
}
