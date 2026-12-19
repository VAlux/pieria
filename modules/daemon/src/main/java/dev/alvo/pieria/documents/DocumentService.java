package dev.alvo.pieria.documents;

import dev.alvo.pieria.config.DocumentProperties;
import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaders;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.error.PayloadTooLargeException;
import dev.alvo.pieria.domain.error.TooManyFilesException;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.harvest.SessionMemories;
import dev.alvo.pieria.provenance.SourceSwitchListener;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.Hash;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Adds documents to a profile and reads, retries and forgets them. Adding only stores the original
 * and queues the document; {@link DocumentWorker} reads and ingests it in the background.
 *
 * <p>A document's id is content-addressed, so dropping the same bytes (or the same link) again is a
 * duplicate of the first, including when two drops race: the row insert decides, and the loser's
 * write of the original put the same bytes at the same path.
 */
@Service
public class DocumentService {

  static final String PASTED_MEDIA_TYPE = "text/markdown";
  private static final Duration STOP_TIMEOUT = Duration.ofSeconds(30);
  private static final String UNKNOWN_MEDIA_TYPE = "application/octet-stream";

  /** The outcome of one dropped item; {@code addedAt} is the first drop's when it is a duplicate. */
  public record Added(String documentId, boolean duplicate, Instant addedAt) {
  }

  /** One uploaded file; {@code lastModifiedMillis} is the file's own date when the browser knows it. */
  public record Upload(String fileName, byte[] bytes, Long lastModifiedMillis) {
  }

  public record Page(List<Document> items, long total) {
  }

  public record Detail(Document document, List<DocumentPart> parts) {
  }

  /** The stored original, with what serving it needs: {@code inline} only when the browser can show it safely. */
  public record Original(byte[] bytes, String mediaType, String fileName, boolean inline) {
  }

  private final MemoryStore memories;
  private final DocumentStore documents;
  private final DocumentFiles files;
  private final DocumentReaders readers;
  private final LinkFetcher fetcher;
  private final DocumentWorker worker;
  private final DocumentProperties properties;
  private final SourceSwitchListener switchListener;

  public DocumentService(MemoryStore memories, DocumentStore documents, DocumentFiles files, DocumentReaders readers,
                         LinkFetcher fetcher, DocumentWorker worker, DocumentProperties properties,
                         SourceSwitchListener switchListener) {
    this.memories = memories;
    this.documents = documents;
    this.files = files;
    this.readers = readers;
    this.fetcher = fetcher;
    this.worker = worker;
    this.properties = properties;
    this.switchListener = switchListener;
  }

  /**
   * Adds dropped files. Every file is checked before any is stored, so a refused request adds nothing.
   *
   * @throws PayloadTooLargeException  when a file is over the size limit
   * @throws dev.alvo.pieria.documents.read.UnsupportedFormatException when no reader accepts a file
   */
  public List<Added> addFiles(String profile, List<Upload> uploads, boolean own) {
    Profile owner = profile(profile);
    if (uploads == null || uploads.isEmpty()) {
      throw new IllegalArgumentException("at least one file is required");
    }
    if (uploads.size() > TooManyFilesException.MAX_FILES) {
      throw new TooManyFilesException();
    }
    List<DocumentReader> accepted = new ArrayList<>(uploads.size());
    for (Upload upload : uploads) {
      checkSize(upload.bytes(), upload.fileName());
      accepted.add(readers.forFile(upload.fileName(), upload.bytes()));
    }
    Instant now = Instant.now();
    List<Added> added = new ArrayList<>(uploads.size());
    for (int i = 0; i < uploads.size(); i++) {
      Upload upload = uploads.get(i);
      DocumentFormat format = accepted.get(i).format();
      String id = DocumentIdentity.documentId(owner.id(), DocumentIdentity.forBytes(upload.bytes()));
      String name = upload.fileName() == null || upload.fileName().isBlank() ? null : upload.fileName();
      Instant date = upload.lastModifiedMillis() == null ? now : Instant.ofEpochMilli(upload.lastModifiedMillis());
      Document document = new Document(id, owner.id(), DocumentSource.FILE, format.id(),
        name == null ? format.displayName() + " document" : name, name, null, format.originalMediaType(),
        (long) upload.bytes().length, Hash.sha256Hex(upload.bytes()), trust(own), DocumentIdentity.sessionId(id), date,
        DocumentStatus.QUEUED, null, 0, 0, null, now, null, true);
      added.add(add(document, upload.bytes()));
    }
    worker.wake();
    return added;
  }

  /**
   * Adds a link; it is fetched by the worker. Links are always outside content.
   *
   * @throws IllegalArgumentException when it is not an http(s) URL or its host is not allowed
   */
  public Added addLink(String profile, String url) {
    Profile owner = profile(profile);
    fetcher.check(url);
    String normalized = DocumentIdentity.normalizeUrl(url);
    String id = DocumentIdentity.documentId(owner.id(), DocumentIdentity.forUrl(url));
    Document document = new Document(id, owner.id(), DocumentSource.LINK, null, normalized, null, normalized, null,
      null, null, DocumentTrust.OUTSIDE, DocumentIdentity.sessionId(id), null, DocumentStatus.QUEUED, null, 0, 0, null,
      Instant.now(), null, true);
    Added added = add(document, null);
    worker.wake();
    return added;
  }

  /** Adds pasted text, stored as UTF-8 Markdown and titled by {@code title} or its first line. */
  public Added addText(String profile, String text, String title, boolean own) {
    Profile owner = profile(profile);
    if (text == null || text.isBlank()) {
      throw new IllegalArgumentException("text is required");
    }
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    checkSize(bytes, "the text");
    String id = DocumentIdentity.documentId(owner.id(), DocumentIdentity.forBytes(bytes));
    Instant now = Instant.now();
    String name = title == null || title.isBlank() ? PastedText.defaultTitle(text) : title.strip();
    Document document = new Document(id, owner.id(), DocumentSource.TEXT, readers.forPastedText().format().id(), name,
      null, null, PASTED_MEDIA_TYPE, (long) bytes.length, Hash.sha256Hex(bytes), trust(own),
      DocumentIdentity.sessionId(id), now, DocumentStatus.QUEUED, null, 0, 0, null, now, null, true);
    Added added = add(document, bytes);
    worker.wake();
    return added;
  }

  /** The profile's documents, newest first. */
  public Page list(String profile, int limit, int offset) {
    if (limit < 1 || limit > 200) {
      throw new IllegalArgumentException("limit must be between 1 and 200");
    }
    if (offset < 0) {
      throw new IllegalArgumentException("offset must not be negative");
    }
    String profileId = profile(profile).id();
    return new Page(documents.list(profileId, limit, offset), documents.count(profileId));
  }

  public Detail get(String profile, String id) {
    return get(profile, id, true);
  }

  /** The document; with {@code withParts} false its parts are not read at all, so the list is empty. */
  public Detail get(String profile, String id, boolean withParts) {
    Document document = document(profile, id);
    return new Detail(document, withParts ? documents.parts(document.id()) : List.of());
  }

  /**
   * The stored original of the document.
   *
   * @throws NotFoundException also when the original isn't stored yet (a link not fetched)
   */
  public Original original(String profile, String id) {
    Document document = document(profile, id);
    if (!files.exists(document.profileId(), document.id())) {
      throw new NotFoundException("The original of document '" + id + "' isn't stored yet");
    }
    DocumentFormat format = format(document.format());
    String mediaType = document.mediaType() == null ? UNKNOWN_MEDIA_TYPE : document.mediaType();
    return new Original(files.read(document.profileId(), document.id()), mediaType, fileName(document, format),
      format != null && format.inlineViewable());
  }

  /**
   * Queues a failed document again.
   *
   * @throws ConflictException when it has not failed
   */
  public Document retry(String profile, String id) {
    Document document = document(profile, id);
    if (document.status() != DocumentStatus.FAILED) {
      throw new ConflictException("Only a failed document can be retried; this one is "
        + document.status().name().toLowerCase(Locale.ROOT));
    }
    Document queued = document.withStatus(DocumentStatus.QUEUED, null);
    documents.update(queued);
    worker.wake();
    return queued;
  }

  /**
   * Changes a document's settings; a null {@code synthesis} keeps the stored value. The listener hears of a real flip only.
   *
   * @throws NotFoundException when the document is not in the profile
   */
  public Document update(String profile, String id, Boolean synthesis) {
    Document document = document(profile, id);
    if (synthesis == null || synthesis == document.synthesis()) {
      return document;
    }
    documents.setSynthesis(document.id(), synthesis);
    switchListener.switched(document.profileId(), DocumentIdentity.sourceId(document.id()), synthesis);
    return document.withSynthesis(synthesis);
  }

  /**
   * Forgets the document: its memories (except the person's corrections), its messages, chunk ledger,
   * parts and row, then the original. A running ingest of it is cancelled and awaited first. For an
   * outside document the switch listener then hears that its source is gone, as for a removed harvest
   * source, so clusters resting on the kept corrections are dirtied.
   *
   * @throws ConflictException when the running ingest does not stop in time
   */
  public void forget(String profile, String id) {
    Document document = document(profile, id);
    String profileId = document.profileId();
    String sessionId = document.sessionId();
    worker.whileStopped(document.id(), STOP_TIMEOUT, () -> {
      SessionMemories.forgetExceptCorrections(memories, profileId, sessionId);
      memories.deleteSessionMessages(profileId, sessionId);
      memories.clearChunkLedger(profileId, sessionId);
      documents.delete(document.id());
      files.delete(profileId, document.id());
      if (document.trust() == DocumentTrust.OUTSIDE) {
        switchListener.switched(profileId, DocumentIdentity.sourceId(document.id()), false);
      }
    });
  }

  /**
   * Stores a new document's original, then its row; the row insert decides a race between two drops
   * of the same item. A duplicate leaves the stored original alone, since its bytes are the same.
   */
  private Added add(Document document, byte[] original) {
    Document existing = documents.find(document.profileId(), document.id()).orElse(null);
    if (existing != null) {
      return new Added(existing.id(), true, existing.addedAt());
    }
    if (original != null) {
      files.write(document.profileId(), document.id(), original);
    }
    if (documents.insertIfAbsent(document)) {
      return new Added(document.id(), false, document.addedAt());
    }
    Instant firstAdded = documents.find(document.profileId(), document.id()).map(Document::addedAt)
      .orElse(document.addedAt());
    return new Added(document.id(), true, firstAdded);
  }

  private void checkSize(byte[] bytes, String what) {
    if (bytes.length > properties.maxFileBytes()) {
      long megabytes = properties.maxFileBytes() / (1024 * 1024);
      throw new PayloadTooLargeException((what == null || what.isBlank() ? "a file" : what)
        + " is larger than the " + (megabytes > 0 ? megabytes + " MB" : properties.maxFileBytes() + " byte") + " limit");
    }
  }

  private static DocumentTrust trust(boolean own) {
    return own ? DocumentTrust.OWN : DocumentTrust.OUTSIDE;
  }

  /** The name to download the original as: the dropped name, else the title with the format's extension. */
  private static String fileName(Document document, DocumentFormat format) {
    if (document.fileName() != null) {
      return document.fileName();
    }
    if (format == null || format.extensions().isEmpty()) {
      return document.title();
    }
    String extension = "." + format.extensions().getFirst();
    return document.title().toLowerCase(Locale.ROOT).endsWith(extension) ? document.title() : document.title() + extension;
  }

  private DocumentFormat format(String formatId) {
    if (formatId == null) {
      return null;
    }
    return readers.formats().stream().filter(format -> format.id().equals(formatId)).findFirst().orElse(null);
  }

  private Profile profile(String name) {
    return memories.findProfile(name).orElseThrow(() -> NotFoundException.profile(name));
  }

  private Document document(String profile, String id) {
    String profileId = profile(profile).id();
    return documents.find(profileId, id).orElseThrow(() -> NotFoundException.document(id));
  }
}
