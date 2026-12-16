package dev.alvo.pieria.storage;

import dev.alvo.pieria.wiki.WikiRepository;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Transaction-bound SQLite wiki implementation, reached only through MemoryStore. */
final class SqliteWikiStore implements WikiRepository {
  private final JdbcClient db;
  private final MemoryStore memories;
  SqliteWikiStore(JdbcClient db, MemoryStore memories) { this.db=db; this.memories=memories; }

  void deleteProfile(String profileId) {
    for (String table : new String[]{"wiki_article_citations","wiki_articles","wiki_outline","wiki_subject_memories","wiki_subjects"})
      db.sql("DELETE FROM "+table+" WHERE profile_id=?").param(profileId).update();
    db.sql("DELETE FROM wiki_fts WHERE profile_id=?").param(profileId).update();
  }
}
