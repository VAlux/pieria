package dev.alvo.pieria.documents;

import dev.alvo.pieria.domain.source.SourceObservation;
import java.util.List;
import java.util.Optional;

/** Rows of documents and their parts, separate from {@code MemoryStore} like {@code HarvestStore}. */
public interface DocumentStore {

  /** Inserts the document unless its id exists; true when a row was inserted. Atomic under concurrency. */
  boolean insertIfAbsent(Document d);

  void update(Document d);

  /** Stores a completely read outside document and what changed with it, together. */
  void complete(Document d, SourceObservation observation);

  /** Sets only the switch, so a worker saving a stale copy of the row can never undo it. */
  void setSynthesis(String id, boolean synthesis);

  Optional<Document> find(String profileId, String id);

  Optional<Document> findById(String id);

  List<Document> list(String profileId, int limit, int offset);

  long count(String profileId);

  /** The queued document added earliest (ties by id). */
  Optional<Document> nextQueued();

  /** Puts documents left {@code reading} or {@code ingesting} by a stop back to {@code queued}; returns how many. */
  int requeueInterrupted();

  void replaceParts(String documentId, List<DocumentPart> parts);

  List<DocumentPart> parts(String documentId);

  /** Deletes the parts, then the row. */
  void delete(String id);

  /** Deletes every document row and part of the profile (stored files are not touched). */
  void deleteProfile(String profileId);

  List<String> idsFor(String profileId);

  String profileName(String profileId);
}
