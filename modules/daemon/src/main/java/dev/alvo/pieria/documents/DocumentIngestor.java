package dev.alvo.pieria.documents;

import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.config.DocumentProperties;
import dev.alvo.pieria.config.HarvestProperties;
import dev.alvo.pieria.documents.LinkFetcher.Fetched;
import dev.alvo.pieria.documents.LinkFetcher.LinkFetchException;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaders;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.UnsupportedFormatException;
import dev.alvo.pieria.domain.memory.IngestCitations;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.Message;
import dev.alvo.pieria.domain.source.SourceObservation;
import dev.alvo.pieria.harvest.SessionMemories;
import dev.alvo.pieria.ingestion.ChunkLedgerMode;
import dev.alvo.pieria.ingestion.GraphMode;
import dev.alvo.pieria.ingestion.IngestionService;
import dev.alvo.pieria.ingestion.IngestionResult;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.task.TaskCancelledException;
import dev.alvo.pieria.task.TaskLane;
import dev.alvo.pieria.task.TaskProgress;
import dev.alvo.pieria.tools.Hash;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns one stored document into memories: reads it into parts, sends one message per part through
 * the ingest pipeline in the document's own session, and cites each memory's part.
 *
 * <p>Every run starts clean (the session's messages, chunk ledger and parts go first) and ends by
 * forgetting what an earlier run extracted and this one did not, keeping the person's corrections, so
 * a retry or a restart never leaves near-duplicates of an earlier run.
 */
@Component
public class DocumentIngestor {

  static final String NO_TEXT_MESSAGE =
    "no readable text found — scanned PDFs and images need OCR, which isn't supported yet";
  static final String UNREADABLE_MESSAGE = "the file could not be read";
  static final String MODEL_UNAVAILABLE_MESSAGE = "the model wasn't available — retry once it's running";

  private static final Logger log = LoggerFactory.getLogger(DocumentIngestor.class);
  private static final String LANE = "document";
  private static final String ROLE = "document";
  /**
   * A body line that starts like a transcript turn ({@code [12] Smith et al.}). The transcript gives
   * each message as {@code [i] document: …}, so such a line could be read as the start of turn 12.
   */
  private static final Pattern INDEX_LOOKALIKE = Pattern.compile("(?m)^(\\h*)\\[(\\d+])");

  private final DocumentStore documents;
  private final DocumentFiles files;
  private final DocumentReaders readers;
  private final LinkFetcher fetcher;
  private final IngestionService ingestion;
  private final MemoryStore memories;
  private final HarvestProperties harvest;
  private final DocumentProperties properties;

  public DocumentIngestor(DocumentStore documents, DocumentFiles files, DocumentReaders readers, LinkFetcher fetcher,
                          IngestionService ingestion, MemoryStore memories, HarvestProperties harvest,
                          DocumentProperties properties) {
    this.documents = documents;
    this.files = files;
    this.readers = readers;
    this.fetcher = fetcher;
    this.ingestion = ingestion;
    this.memories = memories;
    this.harvest = harvest;
    this.properties = properties;
  }

  /** A document whose reading or ingesting cannot go on; the message is stored for the person. */
  private static final class DocumentFailure extends RuntimeException {
    DocumentFailure(String message) {
      super(message);
    }
  }

  /**
   * Reads and ingests the document. A failure is recorded on the document and reported in the result;
   * a cancellation is not, and propagates so the caller decides what the document's status becomes.
   *
   * @return {@code {documentId, status, partCount, memoryCount}}
   * @throws IllegalArgumentException  when no document has this id
   * @throws TaskCancelledException    when the task is cancelled
   * @throws ModelUnavailableException when the model can't be reached; the document is marked failed first
   */
  public JsonNode run(String documentId, TaskProgress progress) {
    Document document = documents.findById(documentId)
      .orElseThrow(() -> new IllegalArgumentException("unknown document: " + documentId));
    TaskLane lane = progress.lane(LANE);
    lane.start();
    Document current = document;
    try {
      Instant started = Instant.now();
      Extracted before = extracted(current);
      current = cleanStart(current);
      current = ingest(current, lane, before, started);
      lane.complete();
    } catch (TaskCancelledException e) {
      throw e;
    } catch (ModelUnavailableException e) {
      progress.checkCancelled();
      fail(current, MODEL_UNAVAILABLE_MESSAGE);
      lane.fail();
      throw e;
    } catch (RuntimeException e) {
      // An interrupt can surface as some other exception; a cancelled task is still a cancellation.
      progress.checkCancelled();
      current = fail(current, e);
      lane.fail();
    }
    return result(current);
  }

  /**
   * What earlier runs extracted and is still live, before this run touches anything.
   *
   * @param inForce   each memory with the assertions in force now; the person's own text is left out
   * @param corrected the memories changed since they were extracted (a revision of theirs was replaced)
   */
  private record Extracted(Map<String, Set<String>> inForce, Set<String> corrected) {

    Set<String> knownAssertions() {
      return inForce.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
    }
  }

  private Extracted extracted(Document document) {
    Map<String, Set<String>> inForce = new LinkedHashMap<>();
    Set<String> corrected = new LinkedHashSet<>();
    for (String memoryId : memories.activeMemoryIdsInSession(document.profileId(), document.sessionId())) {
      if (SessionMemories.isUsersOwnText(memories, document.profileId(), memoryId)) {
        continue;
      }
      List<RevisionResponse> revisions = memories.revisions(document.profileId(), memoryId);
      inForce.put(memoryId, revisions.stream().filter(SessionMemories::inForce).map(RevisionResponse::assertionId)
        .collect(Collectors.toSet()));
      if (revisions.stream().anyMatch(revision -> revision.recordedTo() != null)) {
        corrected.add(memoryId);
      }
    }
    return new Extracted(inForce, corrected);
  }

  /**
   * Clears what a run reads and writes from scratch: the session's messages, its chunk ledger and the
   * parts. Memories are not forgotten here. Memory ids hash the wording, and a forgotten id stays
   * forgotten, so a memory this run words the same way must keep its id live; {@link #reconcile}
   * forgets the rest once the run has stored its own.
   */
  private Document cleanStart(Document document) {
    memories.deleteSessionMessages(document.profileId(), document.sessionId());
    memories.clearChunkLedger(document.profileId(), document.sessionId());
    documents.replaceParts(document.id(), List.of());
    Document reading = document.withStatus(DocumentStatus.READING, null).withResult(0, null);
    documents.update(reading);
    return reading;
  }

  private Document ingest(Document document, TaskLane lane, Extracted before, Instant started) {
    lane.onPhase("reading", 0, 0);
    Original original = original(document);
    Document current = original.document();
    ReadLimits limits = ReadLimits.standard().withRowsPerPart(properties.spreadsheetRowsPerPart());
    ReadDocument read =
      DocumentReaders.read(original.reader(), new ReadInput(original.bytes(), current.fileName(), original.url(), limits));
    List<ReadPart> parts = read.parts() == null ? List.of() : read.parts();
    if (parts.isEmpty()) {
      throw new DocumentFailure(NO_TEXT_MESSAGE);
    }

    String title = keepsStoredTitle(current, original.bytes()) || read.title() == null || read.title().isBlank()
      ? current.title()
      : read.title();
    Instant date = original.datedByFetch() || read.date() == null ? current.documentDate() : read.date();
    List<DocumentPart> stored = new ArrayList<>(parts.size());
    for (int i = 0; i < parts.size(); i++) {
      ReadPart part = parts.get(i);
      stored.add(new DocumentPart(current.id(), i, part.locator(), part.label(), part.text()));
    }
    documents.replaceParts(current.id(), stored);
    current = current.withRead(title, date, parts.size()).withStatus(DocumentStatus.INGESTING, null);
    documents.update(current);

    String format = original.reader().format().displayName();
    String name = displayTitle(current);
    List<Message> messages = new ArrayList<>(parts.size());
    List<IngestCitations.PartRef> refs = new ArrayList<>(parts.size());
    for (ReadPart part : parts) {
      messages.add(new Message(null, current.sessionId(), ROLE, content(format, name, part), date));
      refs.add(new IngestCitations.PartRef(part.locator(), part.label()));
    }
    IngestOrigin origin = current.trust() == DocumentTrust.OUTSIDE
      ? new IngestOrigin(DocumentIdentity.sourceId(current.id()), LANE, name, current.url())
      : null;
    IngestCitations citations = new IngestCitations(current.id(), current.format(), name, current.url(), refs);
    IngestionResult result = ingestion.ingestDetailed(documents.profileName(current.profileId()), current.sessionId(),
      messages, null, GraphMode.DEFERRED, ChunkLedgerMode.DISABLED, lane, origin, harvest.extractionConcurrency(),
      citations);
    reconcile(current, before, result, date == null ? started : date);
    if (result.incompleteChunks() > 0) {
      throw new DocumentFailure("extraction or verification was incomplete — retry to finish");
    }

    int memoryCount = memories.activeMemoryIdsInSession(current.profileId(), current.sessionId()).size();
    current = current.withStatus(DocumentStatus.READY, null).withResult(memoryCount, Instant.now());
    if (origin == null) {
      documents.update(current);
    } else {
      documents.complete(current, SourceObservation.of(current.profileId(), origin.sourceId(), current.id(), current.sessionId(), false,
        parts.stream().map(part -> new SourceObservation.Part(part.label(), Hash.hash128(part.text()))).toList(),
        result.memories().stream().map(Memory::id).collect(Collectors.toSet())));
    }
    return current;
  }

  /**
   * Forgets what earlier runs extracted and this one did not, and keeps the person's corrections of
   * what it extracted again. Unreadable model output says nothing about the document, so a run with
   * any forgets nothing; the next run reconciles.
   */
  private void reconcile(Document document, Extracted before, IngestionResult result, Instant at) {
    Set<String> produced = result.memories().stream().map(Memory::id).collect(Collectors.toSet());
    if (result.incompleteChunks() == 0) {
      before.inForce().keySet().stream()
        .filter(memoryId -> !produced.contains(memoryId))
        .forEach(memoryId -> memories.forgetMemory(document.profileId(), memoryId));
    }
    SessionMemories.keepCorrections(memories, document.profileId(), before.corrected(), before.knownAssertions(),
      produced, at);
  }

  /**
   * Pasted text keeps a title the person typed. A title made from its first line, like a file's name or
   * a link's address, gives way to the title the reader finds.
   */
  private static boolean keepsStoredTitle(Document document, byte[] bytes) {
    return document.source() == DocumentSource.TEXT
      && !document.title().equals(PastedText.defaultTitle(new String(bytes, StandardCharsets.UTF_8)));
  }

  /**
   * The document's bytes, the reader for them and the address they were read from. A link is dated by
   * its fetch, never by what the page says about itself, so {@code datedByFetch} keeps the reader's
   * date out; {@code url} is where the page ended up after redirects, so relative links resolve there.
   * A link counts as fetched only once its format is recorded: bytes written by a run that stopped
   * before recording it are fetched again, since a page's type comes from its response, not its bytes.
   */
  private record Original(Document document, byte[] bytes, DocumentReader reader, String url, boolean datedByFetch) {
  }

  private Original original(Document document) {
    if (document.source() == DocumentSource.LINK
      && (document.format() == null || !files.exists(document.profileId(), document.id()))) {
      Fetched page = fetcher.fetch(document.url());
      DocumentReader reader = readers.forLink(page.contentType(), page.finalUrl(), page.body());
      files.write(document.profileId(), document.id(), page.body());
      Document fetched = document
        .withOriginal(reader.format().id(), reader.format().originalMediaType(), page.body().length,
          Hash.sha256Hex(page.body()))
        .withRead(document.title(), page.fetchedAt(), document.partCount());
      documents.update(fetched);
      return new Original(fetched, page.body(), reader, page.finalUrl(), true);
    }
    byte[] bytes = files.read(document.profileId(), document.id());
    DocumentReader reader = document.format() == null
      ? readers.forFile(document.fileName(), bytes)
      : readers.byId(document.format());
    return new Original(document, bytes, reader, document.url(), document.source() == DocumentSource.LINK);
  }

  /**
   * The message for one part: a provenance line, a blank line, then the part's text with index
   * look-alikes escaped. Readers never return a blank part; one here would shift every later
   * message index, so it fails the document rather than reaching the pipeline.
   */
  static String content(String format, String title, ReadPart part) {
    if (part.text() == null || part.text().isBlank()) {
      throw new IllegalStateException("a reader returned a blank part");
    }
    String provenance = format + " — " + title + ", " + MemoryOrigin.oneLine(part.label() == null ? "" : part.label()) + ":";
    return provenance + "\n\n" + escapeIndexLookalikes(part.text());
  }

  static String escapeIndexLookalikes(String text) {
    Matcher matcher = INDEX_LOOKALIKE.matcher(text);
    return matcher.replaceAll(match -> Matcher.quoteReplacement(match.group(1) + "\\[" + match.group(2)));
  }

  /** The title as one line, falling back to the file name, the link and the id. */
  private static String displayTitle(Document document) {
    for (String candidate : new String[] {document.title(), document.fileName(), document.url()}) {
      if (candidate != null && !candidate.isBlank()) {
        return MemoryOrigin.oneLine(candidate);
      }
    }
    return document.id();
  }

  private Document fail(Document document, RuntimeException e) {
    String message = switch (e) {
      case DocumentFailure failure -> failure.getMessage();
      case UnreadableDocumentException unreadable -> unreadable.getMessage();
      case UnsupportedFormatException unsupported -> unsupported.getMessage();
      case LinkFetchException fetch -> fetch.getMessage();
      default -> null;
    };
    if (message == null || message.isBlank()) {
      log.warn("document {}: ingest failed", document.id(), e);
      message = UNREADABLE_MESSAGE;
    } else {
      log.info("document {}: {}", document.id(), message);
    }
    return fail(document, message);
  }

  private Document fail(Document document, String message) {
    // The run may have stored the fetched original or the read title since it last held the row.
    Document latest = documents.findById(document.id()).orElse(document);
    int memoryCount = memories.activeMemoryIdsInSession(latest.profileId(), latest.sessionId()).size();
    Document failed = latest.withStatus(DocumentStatus.FAILED, message).withResult(memoryCount, Instant.now());
    documents.update(failed);
    return failed;
  }

  private static JsonNode result(Document document) {
    return JsonNodeFactory.instance.objectNode()
      .put("documentId", document.id())
      .put("status", document.status().name().toLowerCase(Locale.ROOT))
      .put("partCount", document.partCount())
      .put("memoryCount", document.memoryCount());
  }
}
