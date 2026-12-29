package dev.alvo.pieria.freshness;

import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.code.CodeIndexingService;
import dev.alvo.pieria.code.CodeIndexingService.SourceFile;
import dev.alvo.pieria.code.CodeParser;
import dev.alvo.pieria.dispute.DisputeFixture;
import dev.alvo.pieria.documents.Document;
import dev.alvo.pieria.documents.DocumentPart;
import dev.alvo.pieria.documents.DocumentSource;
import dev.alvo.pieria.documents.DocumentStatus;
import dev.alvo.pieria.documents.DocumentTrust;
import dev.alvo.pieria.documents.SqliteDocumentStore;
import dev.alvo.pieria.domain.code.CodeSymbolKind;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.freshness.Dependency.Kind;
import dev.alvo.pieria.domain.freshness.Dependency.Reason;
import dev.alvo.pieria.domain.freshness.Dependency.State;
import dev.alvo.pieria.domain.freshness.Dependency.Target;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.harvest.HarvestItem;
import dev.alvo.pieria.harvest.SqliteHarvestStore;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.storage.SqliteCodeIndexStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FreshnessTests {
  private static final String DOC = "0123456789abcdef0123456789abcdef";
  @TempDir Path temp;
  private Path root;
  private DisputeFixture fx;
  private FreshnessService service;
  private CodeIndexingService indexing;
  private SqliteHarvestStore harvest;
  private SqliteDocumentStore documents;

  /** Reads lines such as {@code run(int a) body} as methods, and names repeated ones by their order as Tree-sitter does. */
  private static final class LineParser implements CodeParser {
    @Override public boolean supports(String language) { return true; }

    @Override public ParseResult parse(ParseInput input) {
      List<ParsedSymbol> symbols = new ArrayList<>();
      Map<String, Integer> seen = new HashMap<>();
      String[] lines = input.content().split("\n");
      for (int i = 0; i < lines.length; i++) {
        if (!lines[i].matches("\\w+\\(.*\\).*")) continue;
        String name = lines[i].substring(0, lines[i].indexOf('('));
        String signature = lines[i].substring(0, lines[i].indexOf(')') + 1);
        String qualified = "C#" + name + "(" + (signature.endsWith("()") ? 0 : signature.split(",").length) + ")";
        int nth = seen.merge(qualified, 1, Integer::sum);
        symbols.add(new ParsedSymbol(CodeSymbolKind.METHOD, name, nth == 1 ? qualified : qualified + "~" + nth, signature, "public", i + 1, i + 1, null));
      }
      return new ParseResult(symbols, List.of(), !input.content().contains("BROKEN"));
    }
  }

  @BeforeEach void setUp() throws Exception {
    fx = new DisputeFixture(temp);
    root = Files.createDirectory(temp.resolve("repo"));
    service = new FreshnessService(fx.store);
    indexing = new CodeIndexingService(fx.store, new SqliteCodeIndexStore(fx.jdbc), List.of(new LineParser()), fx.transactions);
    harvest = new SqliteHarvestStore(fx.jdbc);
    documents = new SqliteDocumentStore(fx.jdbc, fx.transactions);
  }

  @AfterEach void tearDown() { fx.close(); }

  private void write(String path, String content) throws Exception {
    Files.createDirectories(root.resolve(path).getParent());
    Files.writeString(root.resolve(path), content);
  }

  /** Scans what is on disk, leaving out {@code skipped} as a scan does with a file that is too large. */
  private void scan(String... skipped) throws Exception {
    scan(root, skipped);
  }

  private void scan(Path at, String... skipped) throws Exception {
    scanAs(at, "example.com/a/b", skipped);
  }

  private void scanAs(Path at, String remote, String... skipped) throws Exception {
    List<SourceFile> files = new ArrayList<>();
    try (var paths = Files.walk(at)) {
      for (Path file : paths.filter(Files::isRegularFile).sorted().toList()) {
        String path = at.relativize(file).toString();
        if (!List.of(skipped).contains(path)) files.add(new SourceFile(path, "java", null, Files.readString(file)));
      }
    }
    indexing.indexRepository("work", at, remote, files, false, IngestProgressListener.noop());
  }

  private Target target(Kind kind, String text) {
    return service.targets("work", text, null, SourceFilter.NONE).stream().filter(t -> t.kind() == kind).findFirst().orElseThrow();
  }

  private Dependency link(String memory, Target target) {
    return service.attach("work", memory, fx.revision(memory), target.ref()).dependency();
  }

  private Dependency only(String memory) {
    var found = service.ofMemory("work", memory, null, null, SourceFilter.NONE);
    assertThat(found).hasSize(1);
    return found.getFirst();
  }

  private void expect(String memory, State state, Reason reason) {
    assertThat(only(memory)).returns(state, Dependency::state).returns(reason, Dependency::reason);
  }

  private Dependency review(Dependency shown, String action, Target target) {
    return service.review("work", shown.id(), action, shown.versionId(), shown.observationId(), target == null ? null : target.ref()).orElse(null);
  }

  private void item(String externalId, String hash) {
    harvest.upsertItem(new HarvestItem("jira-a", externalId, "s-" + externalId, hash, null, 0, "r"));
  }

  private void document(String id, DocumentTrust trust, String... parts) {
    documents.insertIfAbsent(new Document(id, fx.profile, DocumentSource.FILE, "pdf", "Contract", "c.pdf", null, "application/pdf",
      1L, id, trust, "doc:" + id, null, DocumentStatus.READY, null, 0, 0, null, Instant.now(), null, true));
    parts(id, parts);
  }

  private void parts(String id, String... parts) {
    List<DocumentPart> stored = new ArrayList<>();
    for (int i = 0; i < parts.length; i++) stored.add(new DocumentPart(id, i, Map.of("page", i + 1), "page " + (i + 1), parts[i]));
    documents.replaceParts(id, stored);
  }

  // ---- code ----

  @Test void onlyTheChangedOverloadNeedsReview() throws Exception {
    write("src/C.java", "class\nrun(int a) one\nrun(String b) two\nstop() three\n");
    scan();
    var overloads = service.targets("work", "C#run", null, SourceFilter.NONE);
    assertThat(overloads).hasSize(2);
    Instant scanned = Instant.now();
    String first = fx.own("Decision one"), second = fx.own("Decision two"), third = fx.own("Decision three"), file = fx.own("Decision file");
    Target integer = overloads.stream().filter(t -> t.detail().contains("int a")).findFirst().orElseThrow();
    Target string = overloads.stream().filter(t -> t.detail().contains("String b")).findFirst().orElseThrow();
    link(first, integer);
    link(second, string);
    link(third, target(Kind.CODE_SYMBOL, "stop"));
    link(file, target(Kind.CODE_FILE, "C.java"));
    assertThat(only(file).checkedAt()).isBefore(scanned);
    assertThat(only(first).checkedAt()).isBefore(scanned);
    var validity = fx.store.selectedValidity(second, fx.store.temporalSnapshot(null, null));
    scan();
    scan();
    for (String memory : List.of(first, second, third, file)) expect(memory, State.CURRENT, Reason.UNCHANGED);
    assertThat(only(first).granularity()).isEqualTo("symbol");

    // Swapping the overloads swaps the names their order gives them, and changing one leaves the other alone.
    write("src/C.java", "class\n\nrun(String b) TWO\nrun(int a) one\nstop() three\n");
    scan();
    expect(first, State.CURRENT, Reason.UNCHANGED);
    expect(second, State.NEEDS_REVIEW, Reason.CHANGED);
    expect(third, State.CURRENT, Reason.UNCHANGED);
    expect(file, State.NEEDS_REVIEW, Reason.CHANGED);

    assertThat(review(only(second), "confirm", null).state()).isEqualTo(State.CURRENT);
    assertThat(fx.store.selectedValidity(second, fx.store.temporalSnapshot(null, null))).isEqualTo(validity);
    assertThat(fx.jdbc.sql("SELECT COUNT(*) FROM memories WHERE slept_at IS NOT NULL").query(Integer.class).single()).isZero();
  }

  @Test void aSymbolCanChangeItsSignatureOrLeaveItsFile() throws Exception {
    write("src/C.java", "run(int a) one\nstop() x\ngo(int a) 1\ngo(int b) 2\n");
    scan();
    String run = fx.own("About run"), stop = fx.own("About stop"), go = fx.own("About go");
    link(run, target(Kind.CODE_SYMBOL, "run"));
    link(stop, target(Kind.CODE_SYMBOL, "stop"));
    link(go, target(Kind.CODE_SYMBOL, "go"));
    write("src/C.java", "run(int a, int b) one\ngo(long a) 1\ngo(long b) 2\n");
    scan();
    expect(run, State.NEEDS_REVIEW, Reason.CHANGED);
    expect(stop, State.NEEDS_REVIEW, Reason.NOT_FOUND);
    expect(go, State.NEEDS_REVIEW, Reason.AMBIGUOUS);
    assertThatThrownBy(() -> review(only(stop), "confirm", null)).isInstanceOf(ConflictException.class);
    write("src/C.java", "nothing here can be parsed");
    scan();
    expect(run, State.UNKNOWN, Reason.UNREADABLE);
  }

  @Test void aHalfEditedFileSaysNothingAboutAMethodItLost() throws Exception {
    write("src/C.java", "run(int a) one\nrun(String b) two\nstop() x\n");
    scan();
    String run = fx.own("About run"), stop = fx.own("About stop"), kept = fx.own("About the other run");
    var overloads = service.targets("work", "C#run", null, SourceFilter.NONE);
    link(run, overloads.stream().filter(t -> t.detail().contains("int a")).findFirst().orElseThrow());
    link(kept, overloads.stream().filter(t -> t.detail().contains("String b")).findFirst().orElseThrow());
    link(stop, target(Kind.CODE_SYMBOL, "stop"));

    write("src/C.java", "BROKEN\nrun(String b) two\n");
    scan();
    expect(stop, State.UNKNOWN, Reason.UNREADABLE);
    expect(run, State.UNKNOWN, Reason.UNREADABLE);
    expect(kept, State.CURRENT, Reason.UNCHANGED);

    write("src/C.java", "run(String b) two\n");
    scan();
    expect(stop, State.NEEDS_REVIEW, Reason.NOT_FOUND);
    expect(run, State.NEEDS_REVIEW, Reason.CHANGED);
  }

  @Test void aRenameIsSuggestedOnlyWhenItIsUnambiguous() throws Exception {
    for (String name : List.of("moved", "edited", "copied", "reused")) write("src/" + name + ".java", name + "() body\n");
    scan();
    Map<String, String> memories = new HashMap<>();
    for (String name : List.of("moved", "edited", "copied", "reused")) {
      memories.put(name, fx.own("Decision on " + name));
      link(memories.get(name), target(Kind.CODE_FILE, name + ".java"));
    }
    String symbol = fx.own("Decision on the method");
    link(symbol, target(Kind.CODE_SYMBOL, "moved"));

    for (String name : List.of("moved", "edited", "copied", "reused")) Files.delete(root.resolve("src/" + name + ".java"));
    write("lib/moved.java", "moved() body\n");
    write("lib/edited.java", "edited() other body\n");
    write("lib/copy1.java", "copied() body\n");
    write("lib/copy2.java", "copied() body\n");
    write("src/reused.java", "unrelated() code\n");
    scan();
    expect(memories.get("moved"), State.NEEDS_REVIEW, Reason.MOVED);
    expect(memories.get("edited"), State.SOURCE_MISSING, Reason.MISSING);
    expect(memories.get("copied"), State.NEEDS_REVIEW, Reason.AMBIGUOUS);
    expect(memories.get("reused"), State.NEEDS_REVIEW, Reason.CHANGED);

    Dependency moved = only(symbol);
    assertThat(moved.movedTo().label()).isEqualTo("C#moved(0) in lib/moved.java");
    assertThatThrownBy(() -> review(moved, "confirm", null)).isInstanceOf(ConflictException.class);
    assertThat(review(moved, "relink", moved.movedTo()).state()).isEqualTo(State.CURRENT);
    // Nobody can link to a file the last scan did not find, although its index rows are still there.
    assertThatThrownBy(() -> link(fx.own("Late"), new Target(Kind.CODE_FILE, moved.target().container(), "src/edited.java", "", null)))
      .isInstanceOf(ConflictException.class);

    write("src/edited.java", "edited() body\n");
    scan();
    expect(memories.get("edited"), State.CURRENT, Reason.UNCHANGED);
  }

  @Test void anIncompleteScanNeverEstablishesAbsence() throws Exception {
    write("a.java", "a() 1\n");
    write("b.java", "b() 1\n");
    scan();
    String memory = fx.own("Decision");
    link(memory, target(Kind.CODE_FILE, "a.java"));
    scan("a.java");
    expect(memory, State.UNKNOWN, Reason.UNREADABLE);
    scan();
    expect(memory, State.CURRENT, Reason.UNCHANGED);

    Files.delete(root.resolve("a.java"));
    indexing.index("work", null, List.of(new SourceFile("b.java", "java", null, "b() 1\n")));
    indexing.indexRepository("work", root, null, List.of(), false, IngestProgressListener.noop());
    expect(memory, State.CURRENT, Reason.UNCHANGED);

    // The same path in another checkout is another file.
    Path other = Files.createDirectory(temp.resolve("other"));
    Files.writeString(other.resolve("a.java"), "a() different\n");
    scan(other);
    expect(memory, State.CURRENT, Reason.UNCHANGED);
  }

  @Test void aMovedCheckoutKeepsItsLinks() throws Exception {
    write("a.java", "a() 1\n");
    write("b.java", "b() 1\n");
    scan();
    String a = fx.own("On a"), b = fx.own("On b");
    link(a, target(Kind.CODE_FILE, "a.java"));
    link(b, target(Kind.CODE_FILE, "b.java"));
    Path moved = temp.resolve("moved");
    Files.move(root, moved);
    Files.writeString(moved.resolve("a.java"), "a() 2\n");
    Files.delete(moved.resolve("b.java"));
    scan(moved);
    expect(a, State.NEEDS_REVIEW, Reason.CHANGED);
    expect(b, State.SOURCE_MISSING, Reason.MISSING);

    // Something else in the old folder is another repository, even after another scan of the moved one.
    write("a.java", "a() unrelated\n");
    scanAs(root, "example.com/other");
    Files.writeString(moved.resolve("a.java"), "a() 1\n");
    scan(moved);
    expect(a, State.CURRENT, Reason.UNCHANGED);
    scanAs(root, "example.com/other");
    expect(a, State.CURRENT, Reason.UNCHANGED);
  }

  @Test void onlyTheSameRemoteTakesOverAFolderThatIsGone() throws Exception {
    write("a.java", "a() 1\n");
    scan();
    String memory = fx.own("On a");
    link(memory, target(Kind.CODE_FILE, "a.java"));
    Path moved = temp.resolve("moved");
    Files.move(root, moved);
    Files.writeString(moved.resolve("a.java"), "a() 2\n");
    scanAs(moved, "example.com/other");
    expect(memory, State.CURRENT, Reason.UNCHANGED);
    Path unnamed = temp.resolve("unnamed");
    Files.move(moved, unnamed);
    scanAs(unnamed, null);
    expect(memory, State.CURRENT, Reason.UNCHANGED);
  }

  // ---- sources, documents and memories ----

  @Test void aSourceItemIsComparedByItsAcceptedVersion() {
    item("ACME-1", "v1");
    item("ACME-2", "pending");
    String memory = fx.own("We ship in May");
    assertThat(service.targets("work", "ACME", null, SourceFilter.NONE)).hasSize(1);
    Instant before = Instant.now();
    link(memory, target(Kind.HARVEST_ITEM, "ACME-1"));
    Instant linked = only(memory).checkedAt();
    assertThat(linked).as("linking does not look at the source again").isBefore(before);
    // Being listed says that the item exists, not that it is unchanged.
    harvest.markSeen("jira-a", List.of("ACME-1"), "r2");
    assertThat(only(memory).checkedAt()).isEqualTo(linked);
    harvest.markUnchanged(harvest.findItem("jira-a", "ACME-1").orElseThrow(), "r3");
    assertThat(only(memory).checkedAt()).isAfter(linked);
    expect(memory, State.CURRENT, Reason.UNCHANGED);

    item("ACME-1", "v2");
    expect(memory, State.NEEDS_REVIEW, Reason.CHANGED);
    harvest.deleteItem("jira-a", "ACME-1");
    expect(memory, State.SOURCE_MISSING, Reason.MISSING);
    item("ACME-1", "v1");
    expect(memory, State.CURRENT, Reason.UNCHANGED);

    assertThat(service.ofMemory("work", memory, null, null, SourceFilter.OWN_ONLY)).isEmpty();
    assertThat(service.targets("work", "ACME", null, SourceFilter.OWN_ONLY)).isEmpty();
    harvest.deleteSource("jira-a");
    assertThat(service.ofMemory("work", memory, null, null, SourceFilter.NONE)).isEmpty();
    assertThat(rows("dependencies", "dependency_versions", "dependency_targets", "dependency_observations", "dependency_dismissals", "code_checkouts")).isZero();
  }

  private int rows(String... tables) {
    int rows = 0;
    for (String table : tables) rows += fx.jdbc.sql("SELECT COUNT(*) FROM " + table).query(Integer.class).single();
    return rows;
  }

  @Test void aDocumentPartIsComparedAfterACompleteReadOnly() {
    document(DOC, DocumentTrust.OUTSIDE, "Ends 30 April", "Pay monthly");
    String memory = fx.own("The contract ends in April"), other = fx.own("We pay monthly");
    link(memory, target(Kind.DOCUMENT_PART, "page 1"));
    link(other, target(Kind.DOCUMENT_PART, "page 2"));
    assertThat(only(memory).checkedAt()).isEqualTo(documents.findById(DOC).orElseThrow().addedAt());
    parts(DOC);
    expect(memory, State.CURRENT, Reason.UNCHANGED);
    parts(DOC, "Ends 30 April", "Pay monthly");
    expect(memory, State.CURRENT, Reason.UNCHANGED);
    parts(DOC, "Ends 31 May");
    expect(memory, State.NEEDS_REVIEW, Reason.CHANGED);
    expect(other, State.SOURCE_MISSING, Reason.MISSING);
    assertThat(only(memory).target().label()).isEqualTo("Contract · page 1");
    assertThat(service.ofMemory("work", memory, null, null, SourceFilter.OWN_ONLY)).isEmpty();

    String before = Instant.now().toString();
    documents.delete(DOC);
    assertThat(service.ofMemory("work", memory, null, null, SourceFilter.NONE)).isEmpty();
    assertThat(service.ofMemory("work", memory, null, before, SourceFilter.NONE)).as("purged from past views too").isEmpty();
  }

  @Test void aSupportingMemoryIsComparedByTheRevisionThatHolds() {
    String base = fx.own("The office is in Kyiv"), ended = fx.own("The lease runs"), claim = fx.own("Meet at the office"), late = fx.own("Pay the lease");
    link(claim, target(Kind.ASSERTION, "office is in"));
    link(late, target(Kind.ASSERTION, "lease runs"));
    expect(claim, State.CURRENT, Reason.UNCHANGED);

    fx.correct(base, "The office is in Lviv");
    expect(claim, State.NEEDS_REVIEW, Reason.REVISED);
    assertThat(only(claim).target().label()).isEqualTo("The office is in Lviv");
    assertThat(review(only(claim), "confirm", null).state()).isEqualTo(State.CURRENT);

    var lease = fx.store.selectedValidity(ended, fx.store.temporalSnapshot(null, null)).getFirst();
    fx.store.revise(fx.profile, ended, new RevisionRequest(lease.assertionId(), lease.revisionId(), null, null, null, Instant.now().toString()));
    expect(late, State.NEEDS_REVIEW, Reason.NO_LONGER_HOLDS);
    assertThatThrownBy(() -> review(only(late), "confirm", null)).isInstanceOf(ConflictException.class);
  }

  @Test void forgettingEitherSideRemovesTheLinkAtEveryCutoff() {
    String base = fx.own("Base fact"), claim = fx.own("Claim one"), second = fx.own("Claim two");
    link(claim, target(Kind.ASSERTION, "Base fact"));
    link(second, target(Kind.ASSERTION, "Base fact"));
    String before = Instant.now().toString();
    fx.store.forgetMemory(fx.profile, claim);
    assertThat(service.list("work", List.of("current"), null, 50, null, null, SourceFilter.NONE).dependencies()).hasSize(1);
    fx.store.forgetMemory(fx.profile, base);
    assertThat(service.ofMemory("work", second, null, before, SourceFilter.NONE)).isEmpty();
    assertThat(rows("dependencies", "dependency_versions", "dependency_targets")).isZero();
  }

  @Test void aHiddenSideHidesTheLink() {
    String outside = fx.outside("Vendor says May"), own = fx.own("We plan for May");
    link(own, target(Kind.ASSERTION, "Vendor says"));
    link(outside, target(Kind.ASSERTION, "We plan"));
    var withoutJira = SourceFilter.of(null, List.of("jira-a"));
    assertThat(service.ofMemory("work", own, null, null, withoutJira)).isEmpty();
    assertThat(service.list("work", List.of("current"), null, 50, null, null, withoutJira).dependencies()).isEmpty();
    assertThat(service.list("work", List.of("current"), null, 50, null, null, SourceFilter.NONE).dependencies()).hasSize(2);
  }

  // ---- time, races and removal ----

  @Test void eachCutoffSeesOnlyWhatWasKnownThen() {
    item("ACME-1", "v1");
    String memory = fx.own("Decision");
    String unlinked = Instant.now().toString();
    link(memory, target(Kind.HARVEST_ITEM, "ACME-1"));
    String linked = Instant.now().toString();
    item("ACME-1", "v2");
    assertThat(service.ofMemory("work", memory, null, unlinked, SourceFilter.NONE)).isEmpty();
    var then = service.ofMemory("work", memory, null, linked, SourceFilter.NONE).getFirst();
    assertThat(then.state()).isEqualTo(State.CURRENT);
    assertThat(then.checkedAt()).isBefore(Instant.parse(linked));
    // The world before the observation is not known, whatever was seen later.
    fx.jdbc.sql("UPDATE validity_segments SET valid_from = '2020-01-01T00:00:00.000000000Z'").update();
    assertThat(service.ofMemory("work", memory, "2021-01-01T00:00:00Z", null, SourceFilter.NONE).getFirst().reason()).isEqualTo(Reason.HISTORY);

    review(only(memory), "detach", null);
    assertThat(service.ofMemory("work", memory, null, null, SourceFilter.NONE)).isEmpty();
    assertThat(service.ofMemory("work", memory, null, linked, SourceFilter.NONE)).hasSize(1);
  }

  @Test void aReviewIsRefusedWhenAnythingChangedSinceItWasShown() throws Exception {
    item("ACME-1", "v1");
    String memory = fx.own("Decision");
    link(memory, target(Kind.HARVEST_ITEM, "ACME-1"));
    item("ACME-1", "v2");
    Dependency shown = only(memory);
    item("ACME-1", "v3");
    assertThatThrownBy(() -> review(shown, "confirm", null)).isInstanceOf(ConflictException.class);

    Dependency again = only(memory);
    Callable<Boolean> confirm = () -> {
      try {
        return review(again, "confirm", null) != null;
      } catch (ConflictException e) {
        return false;
      }
    };
    try (var pool = Executors.newFixedThreadPool(4)) {
      int accepted = 0;
      for (var result : pool.invokeAll(List.of(confirm, confirm, confirm, confirm))) accepted += result.get() ? 1 : 0;
      assertThat(accepted).isOne();
    }
    expect(memory, State.CURRENT, Reason.UNCHANGED);
  }

  @Test void linksAreCheckedAndMadeOnce() {
    String memory = fx.own("Decision"), other = fx.own("Other"), third = fx.own("Third");
    Target target = target(Kind.ASSERTION, "Other");
    Dependency linked = link(memory, target);
    assertThat(service.attach("work", memory, fx.revision(memory), target.ref()).created()).isFalse();
    assertThatThrownBy(() -> link(other, target)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.attach("work", memory, "old", target.ref())).isInstanceOf(ConflictException.class);
    assertThatThrownBy(() -> link(memory, new Target(Kind.HARVEST_ITEM, "jira-a", "NOPE", "", null))).isInstanceOf(NotFoundException.class);
    fx.store.createProfile("elsewhere", null);
    assertThatThrownBy(() -> service.review("elsewhere", linked.id(), "detach", linked.versionId(), linked.observationId(), null))
      .isInstanceOf(NotFoundException.class);
    link(memory, target(Kind.ASSERTION, "Third"));
    assertThatThrownBy(() -> review(linked, "relink", target(Kind.ASSERTION, "Third"))).isInstanceOf(ConflictException.class);
    // A correction is a new claim, and nobody said that it rests on the same things.
    String corrected = fx.correct(memory, "Decision, revised");
    assertThat(service.ofMemory("work", corrected, null, null, SourceFilter.NONE)).isEmpty();
  }

  @Test void suggestsWhatTheMemoryItselfPointsAt() throws Exception {
    write("src/Billing.java", "charge() x\n");
    scan();
    item("ACME-1", "v1");
    String own = fx.own("Charge once, see Billing.java."), outside = fx.outside("Ships in May");
    assertThat(service.targets("work", " ", own, SourceFilter.NONE)).extracting(Target::label).containsExactly("src/Billing.java");
    assertThat(service.targets("work", null, outside, SourceFilter.NONE)).extracting(Target::label).containsExactly("jira ACME-1");
    assertThat(service.ofMemory("work", own, null, null, SourceFilter.NONE)).as("a guess is never linked by itself").isEmpty();
  }

  @Test void deletingTheSpaceRemovesEverything() {
    item("ACME-1", "v1");
    link(fx.own("Decision"), target(Kind.HARVEST_ITEM, "ACME-1"));
    fx.store.deleteProfile(fx.profile);
    assertThat(rows("dependencies", "dependency_versions", "dependency_targets", "dependency_observations", "dependency_dismissals", "code_checkouts")).isZero();
  }
}
