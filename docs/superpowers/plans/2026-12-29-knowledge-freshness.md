# Knowledge Freshness Implementation Plan

> **Kept as a record; do not execute.** It was carried out on a branch that was not merged. The parts that were adopted
> are listed in the [design](../specs/2026-12-29-04a-freshness-suggestions-design.md).

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A person links a memory to the code or memory it rests on, and sees (as does an agent) when that support changed.

**Architecture:** The code index records what it saw; an append-only observation is written for linked targets in the same transaction. A link's state is computed at read time by comparing the accepted fingerprint with the latest observation, or with the validity segments for a supporting memory. There is no worker. The feature follows the shape of `dispute/` throughout.

**Tech Stack:** Java 25, Spring Boot 4, SQLite + Flyway, JUnit 5 + AssertJ, React + TanStack Query + Vitest.

**Spec:** `docs/superpowers/specs/2026-12-29-04a-freshness-suggestions-design.md`

## Global Constraints

- Work on branch `feature/knowledge-freshness`. Leave the user's `.gitignore` change out of every commit.
- Never run `nativeCompile`, `cliDist` or `deployLocal`. Tests use fakes; no network, no Ollama.
- No backfills or compatibility shims; a migration only produces the new schema. Next free number is V24.
- Nothing here may change a memory, its validity, its rank or `slept_at`. No model call and no agent tool is added.
- With no links, recall, context and hook responses are byte-identical to today's.
- Only `needs_review` and `source_missing` reach recall, context, hook and CLI. `unknown` and `current` show in the console only.
- Store hashes and identifiers, never source text. Paths and names are JSON-quoted (`DisputeText.quote`) wherever an agent reads them.
- Follow `.claude/rules/*.md`: thin controllers, `Optional` for lookups only, shared utilities in `shared`.
- Bulk requests hold at most 200 items. List `limit` is 1–200.
- Vocabulary: states `current`, `needs_review`, `source_missing`, `unknown`; kinds `file`, `symbol`, `memory`; bulk outcomes `linked`, `exists`, `stale`; review actions `confirm`, `relink`, `detach`.

## Review Focus

1. **Deleted file still in git's index.** `git ls-files --cached` lists it. It must count as gone, not as unreadable. (Task 2)
2. **A remote URL with a token in it.** The stored repository identity must hold no user info. (Task 2)
3. **Two overloads with the same number of parameters.** They share one row today; each must have its own. (Task 1)
4. **A half-edited file with a syntax error.** A linked method the parser lost is `unknown`, not missing. (Tasks 1, 4)
5. **Text such as `console.log` or `index.ts` in a memory.** An ambiguous or unindexed name suggests nothing. (Task 6)

## File Structure

| File (daemon paths under `modules/daemon/src/main/java/dev/alvo/pieria/`) | Responsibility |
|---|---|
| `resources/db/migration/V24__code_observation.sql`, `V25__dependencies.sql` | Schema |
| `code/SymbolFingerprint.java` | Hash of a symbol's own lines |
| `onboarding/RepositoryIdentity.java` | Which repository a scan speaks for |
| `domain/dependency/Dependency.java` | Records and enums, no behaviour beyond severity order |
| `storage/SqliteDependencyStore.java` | All SQL: targets, observations, links, versions, state |
| `dependency/DependencyMatcher.java` | Pure text → indexed target matching |
| `dependency/DependencyService.java` | Suggestions, accept, review, lists |
| `dependency/DependencyText.java` | The one-line warning for agents |
| `api/controller/DependencyController.java`, `api/conversion/DependencyResponseConverter.java` | REST |
| `console/src/api/dependencies.ts`, `console/src/features/freshness/` | Console |

---

### Task 1: The code index records what it saw

**Files:**
- Create: `V24__code_observation.sql`, `code/SymbolFingerprint.java`
- Modify: `domain/code/CodeFile.java`, `domain/code/CodeSymbol.java`, `code/CodeParser.java`, `code/TreeSitterCodeParser.java`, `code/CodeIndexingService.java`, `storage/SqliteCodeIndexStore.java`
- Test: `code/SymbolFingerprintTests.java` (new), `code/CodeIndexingServiceTests.java`, `code/TreeSitterJavaParserTests.java`

**Interfaces:**
- Produces: `code_files.repository TEXT NOT NULL DEFAULT ''`, `code_files.presence TEXT NOT NULL DEFAULT 'present'` (`present|missing|unread`), `code_files.symbols_complete INTEGER NOT NULL DEFAULT 0`, `code_symbols.body_hash TEXT`.
- `CodeFile` gains `String repository, boolean symbolsComplete`; `CodeSymbol` gains `String bodyHash`. Both are last components; keep the `of` factories' signatures.
- `ParseResult(List<ParsedSymbol> symbols, List<ParsedEdge> edges, boolean complete)`, plus the two-argument constructor, which means `complete = true`. `empty()` is `complete = false`.
- `static String SymbolFingerprint.of(String content, int startLine, int endLine)`; null for a range outside the content.

- [ ] **Step 1: Write failing tests**

```java
// SymbolFingerprintTests
@Test void aUniformShiftOfIndentationKeepsTheFingerprint()   // "a {\n  b\n}" lines 1-3 == "    a {\n      b\n    }"
@Test void relativeIndentationAndTextChangeIt()               // "if x:\n  y\n  z" != "if x:\n  y\nz"
@Test void lineEndingsAndTrailingSpacesDoNotMatter()           // "a\r\nb  " == "a\nb"
@Test void aRangeOutsideTheContentHasNone()                    // of("a", 1, 5) == null, of("a", 0, 0) == null
```

```java
// CodeIndexingServiceTests
@Test void overloadsWithTheSameArityKeepSeparateRowsAndFingerprints()
// Two ParsedSymbols, both qualifiedName "Bar#run(1)", signatures "run(int)" / "run(String)", different line ranges.
// SELECT COUNT(*) FROM code_symbols WHERE qualified_name='Bar#run(1)' == 2, with two distinct body_hash values.
@Test void anEditToOneMethodChangesOnlyItsFingerprintAndItsClass()
@Test void aParserThatThrowsLeavesSymbolsIncomplete()          // symbols_complete == 0; a parsed file has 1
```

```java
// TreeSitterJavaParserTests
@Test void aSyntaxErrorMakesTheResultIncomplete()              // "class A { void a() { " -> complete() is false
@Test void aValidFileIsComplete()
```

- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*SymbolFingerprintTests' --tests '*CodeIndexingServiceTests' --tests '*TreeSitterJavaParserTests'`. Expected: compilation fails on the missing types.

- [ ] **Step 3: Implement**
  - `SymbolFingerprint`: normalize `\r\n`, strip trailing whitespace, remove the smallest leading whitespace among non-blank lines, `Hash.hash128`. A first line that begins mid-line has less indentation than its body, so measure the raw source lines rather than the node text.
  - `indexOne`: compute each symbol's ID from **its own** `ParsedSymbol`. Keep the qualified-name map only for resolving edges and parents.
  - `TreeSitterCodeParser`: `complete = !root.hasError()`. An unsupported language is incomplete.
  - `CodeIndexingService.parse`: the catch branch returns `ParseResult.empty()`, which is now incomplete.
  - Upserting a file sets `presence = 'present'`. `repository` is `''` until Task 2.

- [ ] **Step 4: Run** the same command. Expected: PASS. Then `./gradlew :daemon:test --tests '*code*' --tests '*SqliteCodeIndexStoreTests'`: PASS.
- [ ] **Step 5: Commit** `Record symbol fingerprints and parse completeness in the code index`

---

### Task 2: A scan can confirm that a file is gone

**Files:**
- Create: `onboarding/RepositoryIdentity.java`
- Modify: `onboarding/CodeDiscovery.java`, `onboarding/SourceCodeOnboardingSource.java`, `code/CodeIndexingService.java`, `storage/CodeIndexStore.java`, `storage/SqliteCodeIndexStore.java`, `storage/NoOpCodeIndexStore.java`
- Test: `onboarding/RepositoryIdentityTests.java` (new), `onboarding/CodeDiscoveryTests.java`, `code/CodeIndexingServiceTests.java`

**Interfaces:**
- Consumes: Task 1's columns.
- Produces:
  - `static String RepositoryIdentity.of(Path root)` and the pure `static String normalize(String remote, String prefix)`.
  - `record CodeDiscovery.Scan(List<SourceFile> files, boolean complete)` from `Scan scan()`; `discover()` returns `scan().files()`.
  - `CodeIndexSummary index(String profileName, String treeHash, List<SourceFile> files, boolean reindex, IngestProgressListener progress, String repository)`; existing overloads pass `""`.
  - `void CodeIndexingService.finishScan(String profileName, String repository, Set<String> readPaths, Predicate<String> existsOnDisk)`.
  - `CodeIndexStore.presentPaths(String profileId, String repository)` → `List<String>`, `setPresence(String profileId, String path, String presence)`, `adoptRepository(String profileId, String path, String repository)`.

- [ ] **Step 1: Write failing tests**

```java
// RepositoryIdentityTests
@Test void userInfoSchemeAndSuffixAreDropped() {
  assertThat(normalize("https://user:token@GitHub.com/a/b.git", "")).isEqualTo("github.com/a/b");
  assertThat(normalize("git@github.com:a/b.git", "")).isEqualTo("github.com/a/b");
  assertThat(normalize("ssh://git@github.com:22/a/b", "modules/x/")).isEqualTo("github.com/a/b//modules/x");
}
@Test void aDirectoryWithoutARemoteUsesItsRealPath()
```

```java
// CodeDiscoveryTests
@Test void aFailedWalkIsIncomplete()
@Test void aListingWithoutAnyReadableFileIsIncomplete()
```

```java
// CodeIndexingServiceTests — presence of a path after finishScan
@Test void aPathThatIsNoLongerOnDiskIsMissing()                 // even though git still lists it
@Test void aPathThatExistsButWasNotReadIsUnread()
@Test void aMissingFileThatReturnsUnchangedIsPresentAgain()      // the skip path restores presence
@Test void aScanOfOneRepositoryLeavesAnotherRepositorysFilesAlone()
@Test void aBatchWithoutARepositoryKeepsTheStoredOne()
@Test void theFirstScanAdoptsFilesIndexedWithoutARepository()
```

- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*RepositoryIdentityTests' --tests '*CodeDiscoveryTests' --tests '*CodeIndexingServiceTests'`. Expected: FAIL to compile.

- [ ] **Step 3: Implement**
  - `RepositoryIdentity.of`: run `git config --get remote.origin.url` and `git rev-parse --show-prefix` the way `GitFiles` runs git. If either fails, use `root.toRealPath()`. Lower-case the host only.
  - `Scan.complete`: the listing (git or walk) succeeded and `files` isn't empty. `walkFilesystem` must report its `IOException` instead of returning an empty list as success.
  - `finishScan`: for each present path of this repository not in `readPaths`, set `missing` when it doesn't exist on disk, else `unread`. `SourceCodeOnboardingSource` calls it after `index`, only if the scan is complete, with `path -> Files.exists(root.resolve(path))`. One transaction per file.
  - `indexOne`: a blank repository keeps the stored one. A stored `''` is adopted. A different one replaces it. The unchanged-file skip also updates the repository and restores `presence`.

- [ ] **Step 4: Run** the same command, then `--tests '*onboarding*'`. Expected: PASS.
- [ ] **Step 5: Commit** `Let a complete scan confirm which indexed files are gone`

---

### Task 3: Links, observations and state

**Files:**
- Create: `V25__dependencies.sql`, `domain/dependency/Dependency.java`, `storage/SqliteDependencyStore.java`
- Modify: `storage/MemoryStore.java`, `storage/SqliteMemoryStore.java`, `domain/error/NotFoundException.java`
- Test: `dependency/DependencyFixture.java`, `dependency/DependencyLifecycleTests.java` (new; the fixture wraps `DisputeFixture` and adds a `SqliteCodeIndexStore` and a `CodeIndexingService` with `FakeCodeParser`)

**Schema (V25):**

```sql
CREATE TABLE dependency_targets (
  id TEXT PRIMARY KEY,                 -- Hash.hash128(profile, kind, locator parts)
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  kind TEXT NOT NULL CHECK(kind IN ('file','symbol','memory')),
  repository TEXT, path TEXT, symbol_kind TEXT, qualified_name TEXT, signature TEXT,
  assertion_id TEXT REFERENCES memory_assertions(id),
  checked_at TEXT
);
CREATE INDEX idx_dependency_target_path ON dependency_targets(profile_id, path);
CREATE INDEX idx_dependency_target_assertion ON dependency_targets(assertion_id);
CREATE TABLE dependency_observations (
  target_id TEXT NOT NULL REFERENCES dependency_targets(id) ON DELETE CASCADE,
  sequence INTEGER NOT NULL,
  presence TEXT NOT NULL CHECK(presence IN ('present','missing','ambiguous','unobserved')),
  file_hash TEXT, body_hash TEXT,
  observed_at TEXT NOT NULL,
  PRIMARY KEY(target_id, sequence)
);
CREATE TABLE dependencies (
  id TEXT PRIMARY KEY,
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  revision_id TEXT NOT NULL REFERENCES assertion_revisions(id),
  opened_sequence INTEGER NOT NULL
);
CREATE INDEX idx_dependency_revision ON dependencies(revision_id);
CREATE INDEX idx_dependency_profile ON dependencies(profile_id, opened_sequence);
CREATE TABLE dependency_versions (
  id TEXT PRIMARY KEY,
  dependency_id TEXT NOT NULL REFERENCES dependencies(id) ON DELETE CASCADE,
  target_id TEXT NOT NULL REFERENCES dependency_targets(id),   -- on the version, because relink changes it
  action TEXT NOT NULL CHECK(action IN ('accept','confirm','relink','detach')),
  fingerprint TEXT NOT NULL,
  recorded_from TEXT NOT NULL, recorded_to TEXT,
  from_sequence INTEGER NOT NULL, to_sequence INTEGER
);
CREATE UNIQUE INDEX idx_dependency_current ON dependency_versions(dependency_id) WHERE to_sequence IS NULL;
CREATE INDEX idx_dependency_version_target ON dependency_versions(target_id);
CREATE TABLE dependency_dismissals (
  revision_id TEXT NOT NULL REFERENCES assertion_revisions(id),
  target_id TEXT NOT NULL,             -- the hash only: a dismissed target has no row
  profile_id TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE,
  PRIMARY KEY(revision_id, target_id)
);
```

**Interfaces:**
- Produces, in `Dependency`:

```java
enum Kind { FILE, SYMBOL, MEMORY }                                  // wire(), fromWire()
enum State { CURRENT, UNKNOWN, NEEDS_REVIEW, SOURCE_MISSING }       // ordinal is severity; wire(), fromWire(), warns()
enum Reason { CHANGED, AMBIGUOUS, MISSING, NOT_OBSERVED, SUPPORT_REPLACED, SUPPORT_ENDED }
enum Outcome { LINKED, EXISTS, STALE }
record Target(Kind kind, String repository, String path, String symbolKind, String qualifiedName, String signature, String assertionId)
record Seen(String presence, String fingerprint, Instant checkedAt) // fingerprint is null unless present
record Link(String id, String profileId, String memoryId, String revisionId, Target target, String versionId, String fingerprint,
            Instant confirmedAt, State state, Reason reason, Seen seen)     // reason is null when current
record Request(String revisionId, Target target, String fingerprint)
record Result(Outcome outcome, String linkId)
record Page(List<Link> links, Long nextSequence)
```

- Fingerprints: `file:<hash>`, `body:<hash>` for a symbol with a stored body hash (else `file:`), `memory:<hash of the revision ID and bounds>`.
- `MemoryStore` (defaults throw or return empty, as for disputes):

```java
List<Dependency.Result> linkDependencies(String profileId, List<Dependency.Request> requests);
Optional<Dependency.Seen> dependencyTarget(String profileId, Dependency.Target target);
Dependency.Link reviewDependency(String profileId, String id, String action, String expectedVersionId, String expectedFingerprint, Dependency.Target relinkTo);
List<Dependency.Link> dependencies(Collection<String> memoryIds, TemporalSnapshot snapshot);   // any profile; source filter bound
Dependency.Page dependencies(String profileId, Dependency.State state, Long before, int limit, TemporalSnapshot snapshot);
```

- `SqliteDependencyStore.observeFile(String profileId, String path)`, `forget(String memoryId)`, `deleteProfile(String profileId)`.

- [ ] **Step 1: Write failing tests** in `DependencyLifecycleTests`, each on a real indexed file:

```java
@Test void anAcceptedLinkIsCurrentAndLeavesTheMemoryUntouched()      // memories, assertion_revisions, validity_segments rows equal before/after
@Test void acceptingTwiceReturnsExists()
@Test void aFingerprintThatMovedIsStaleAndTheOthersStillLink()       // [good, stale, good] -> LINKED, STALE, LINKED
@Test void aRevisionThatIsNotCurrentIsStale()
@Test void confirmTakesTheObservedFingerprintAndKeepsHistory()       // two versions, first one closed
@Test void anOutdatedVersionOrFingerprintIsAConflict()               // ConflictException for each
@Test void detachRemovesTheLinkFromReadsAndItCanBeLinkedAgain()
@Test void relinkMovesTheLinkToAnotherTarget()
@Test void correctingTheMemoryEndsTheLink()                          // dependencies(old and new id) empty
@Test void forgettingTheMemoryRemovesItAtEveryCutoff()               // all five tables empty for it; orphaned target gone
@Test void deletingTheProfileRemovesEverything()
```

- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*DependencyLifecycleTests'`. Expected: FAIL to compile.

- [ ] **Step 3: Implement** `SqliteDependencyStore`, following `SqliteDisputeStore` for joins, visibility, versions and the writer lock.
  - **Observing a target** reads only `code_files` and `code_symbols`:
    1. no row, `unread`, or another repository → `unobserved`; `missing` → `missing`;
    2. a file → `present`;
    3. a symbol with equal kind, qualified name and signature → `present`;
    4. else compare names with a trailing `\(\d+\)` removed and equal kind: one → `present`, several → `ambiguous`, none → `missing` if `symbols_complete`, else `unobserved`.
  - Append only when presence or a hash differs from the last observation, and only then open a `temporal_transactions` row. Always update `checked_at`.
  - **State** from the last observation at or before the snapshot sequence: `missing` → SOURCE_MISSING; `ambiguous` → NEEDS_REVIEW; `unobserved` or none → UNKNOWN; `present` → compare the hash of the accepted fingerprint's granularity (a `body:` baseline with no observed body hash is UNKNOWN).
  - `adoptRepository` from Task 2 also updates targets whose repository is `''` for that path, including their IDs' references.
  - `detach` closes the version and appends a `detach` one; reads skip it. Linking the pair again appends `accept` to the same link.
  - `forgetMemory` and `deleteProfile` call the store next to the dispute store. `deleteProfile` must run before `assertion_revisions` and `memory_assertions` rows go.

- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `Store confirmed links between memories and the code they rest on`

---

### Task 4: Indexing observes linked code

**Files:**
- Modify: `storage/CodeIndexStore.java`, `storage/SqliteCodeIndexStore.java`, `storage/NoOpCodeIndexStore.java`, `code/CodeIndexingService.java`
- Test: `dependency/CodeFreshnessTests.java`

**Interfaces:**
- Consumes: `SqliteDependencyStore.observeFile`, `finishScan`.
- Produces: `CodeIndexStore.observeDependencies(String profileId, String path)`, called at the end of `indexOne` (including the skip branch) and after each `setPresence`, in the same transaction.

- [ ] **Step 1: Write failing tests**

```java
@Test void indexingIdenticalContentTwiceStaysCurrentAndAppendsNothing()
@Test void editingOneOverloadLeavesTheOtherCurrent()
@Test void shiftingIndentationStaysCurrentForASymbolAndNeedsReviewForAFile()
@Test void aChangedSignatureNeedsReview()                         // "Bar#run(1)" -> "Bar#run(2)", the only one: CHANGED
@Test void severalCandidatesAreAmbiguous()
@Test void aMethodGoneFromAParsedFileIsMissingAndFromABrokenOneUnknown()
@Test void aDeletedFileIsMissingOnlyAfterACompleteScan()           // POST-style batch without it: still current
@Test void anUnreadFileIsUnknown()
@Test void anotherRepositoryOnTheSamePathIsUnknown()
@Test void revertingTheEditIsCurrentAgain()
@Test void aFailedFileTransactionLeavesNoObservation()             // parser result that makes replaceFileIndex throw
@Test void anEarlierKnownAsOfDoesNotSeeTheLaterChange()
@Test void aLinkMadeWithoutBodyHashesComparesTheWholeFile()        // body_hash set to NULL before linking
```

- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*CodeFreshnessTests'`. Expected: FAIL.
- [ ] **Step 3: Implement** the hook. `observeFile` first checks `idx_dependency_target_path`, so an unlinked file costs one lookup.
- [ ] **Step 4: Run** the same command plus `--tests '*CodeIndexingServiceTests'`. Expected: PASS.
- [ ] **Step 5: Commit** `Observe linked code whenever it is indexed`

---

### Task 5: Links to supporting memories

**Files:**
- Modify: `storage/SqliteDependencyStore.java`
- Test: `dependency/SupportingMemoryTests.java`

**Interfaces:**
- Produces: `Target` of kind `MEMORY` accepted by `linkDependencies`, `dependencyTarget` and `reviewDependency`.

- [ ] **Step 1: Write failing tests**

```java
@Test void aLinkToACurrentMemoryIsCurrent()
@Test void correctingTheSupportNeedsReview()                       // SUPPORT_REPLACED; the link carries no text of either version
@Test void aNewerValueOfItsKeyNeedsReview()                        // keyed supersession: SUPPORT_ENDED
@Test void supportThatExpiredNeedsReview()
@Test void reingestingTheSameSupportStaysCurrent()                 // a harvested item re-extracted to the same text
@Test void aHarvestItemThatStopsSayingItNeedsReview()              // revise with validTo, as HarvestItemIngestor.retire does
@Test void forgettingTheSupportRemovesTheLinkAtEveryCutoff()
@Test void anExcludedSourceHidesTheLink()                          // SourceFilter without jira-a: empty, no count
@Test void aMemoryCannotSupportItselfAndAClusterCannotSupportAnything()  // IllegalArgumentException
@Test void anotherSpacesMemoryIsNotFound()                         // NotFoundException
```

- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*SupportingMemoryTests'`. Expected: FAIL.
- [ ] **Step 3: Implement.** State comes from the target assertion's revisions and segments at the snapshot: the accepted fingerprint still matches → CURRENT; another revision is selected → SUPPORT_REPLACED; none holds → SUPPORT_ENDED. Apply the source filter to the target's memory whatever its state. `checkedAt` is the snapshot's `knownAsOf`. `forget` must delete links on both ends.
- [ ] **Step 4: Run** the same command plus `--tests '*DependencyLifecycleTests'`. Expected: PASS.
- [ ] **Step 5: Commit** `Let a memory rest on another memory`

---

### Task 6: Suggestions

**Files:**
- Create: `dependency/DependencyMatcher.java`, `dependency/DependencyService.java`
- Modify: `storage/MemoryStore.java`, `storage/SqliteMemoryStore.java`, `storage/SqliteDependencyStore.java`
- Test: `dependency/DependencyMatcherTests.java`, `dependency/SuggestionTests.java`

**Interfaces:**
- Produces:
  - `DependencyMatcher(List<Target> files, List<Target> symbols)`, `List<Target> match(String content)`.
  - `record Suggestion(String memoryId, String revisionId, String excerpt, Target target, String fingerprint)`, `record Suggestions(List<Suggestion> items, String nextCursor)`.
  - `DependencyService.suggestions(String profile, String memoryId, String cursor, int limit)`, `link(String profile, List<Request>)`, `dismiss(String profile, List<Request>)`, `forMemory(...)`, `list(String profile, String state, String cursor, int limit)`, `review(...)`, `Optional<String> movedTo(Link)`.
  - `MemoryStore.dependencyCandidates(String profileId, String memoryId, Long before, int limit)`, `dependencyIndex(String profileId)`, `dismissDependencies(String profileId, List<Request>)`.

- [ ] **Step 1: Write failing tests**

```java
// DependencyMatcherTests; index: modules/a/src/Foo.java, modules/b/src/Foo.java, modules/a/src/Bar.java, web/index.ts,
// symbols com.x.Bar, com.x.Bar#run(1), com.x.Bar#run(2), com.x.Bar#stop(0), render
@Test void aFullPathOrAUniqueEndingMatches()        // "see modules/a/src/Foo.java:52." , "Bar.java", "`a/src/Foo.java`"
@Test void anAmbiguousNameMatchesNothing()           // "Foo.java"
@Test void aNameInsideALongerOneMatchesNothing()     // "FooBar.java", "Bar.javax"
@Test void aQualifiedNameMatchesWithoutItsArity()    // "com.x.Bar#stop" -> stop(0)
@Test void anOverloadedNameWithoutArityMatchesNothing()   // "com.x.Bar#run"
@Test void bareNamesAndUnindexedOnesMatchNothing()   // "Bar", "render", "console.log", "https://x.io/web/other.ts"
@Test void aSymbolReplacesItsOwnFile()               // "com.x.Bar#stop in Bar.java" -> only the symbol
```

```java
// SuggestionTests
@Test void onlyThePersonsOwnCurrentStatementsAreOffered()  // outside origin, trace, task, code-index, code-summary, cluster, superseded: none
@Test void linkedAndDismissedPairsAreNotOffered()
@Test void aCorrectedMemoryIsOfferedAgain()
@Test void aFileThatIsMissingOrUnreadIsNotOffered()
@Test void pagesCoverEverySuggestionOnceNewestFirst()
@Test void readingSuggestionsWritesNothing()
@Test void aMovedFileOffersItsOnlyIdenticalCopy()          // movedTo; two copies -> empty
```

- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*DependencyMatcherTests' --tests '*SuggestionTests'`. Expected: FAIL.
- [ ] **Step 3: Implement.** Tokenize the text once and look tokens up in maps from every path suffix and every arity-free qualified name to its target, dropping keys that occur twice. A path token needs a `.` in its last segment; a name token needs a `.` or `#`. Skip tokens that are part of a URL. The service reads candidates in batches of 500 until the page is full, and the cursor is the last memory **examined**, so a page may be short but never skips.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `Suggest links from the paths and names a memory quotes`

---

### Task 7: REST API

**Files:**
- Create: `shared/.../api/request/DependencyLinkRequest.java`, `DependencyReviewRequest.java`; `shared/.../api/response/DependencyResponse.java`, `SuggestionResponse.java`; `api/controller/DependencyController.java`, `api/conversion/DependencyResponseConverter.java`
- Modify: `audit/ProfileAuditFilter.java`
- Test: `dependency/DependencyApiTests.java`, `audit/ProfileAuditFilterTests.java`

**Interfaces:**
- Produces the six routes in the spec's API table and:

```java
record DependencyResponse(String id, String profile, String memoryId, String excerpt, String revisionId, Target target, String versionId, String state,
  String reason, String confirmedAt, String checkedAt, String observedFingerprint, boolean wholeFile, String movedTo)
record DependencyResponse.Target(String kind, String repository, String path, String symbolKind, String qualifiedName, String signature, String memoryId, String assertionId)
record DependencyResponse.Notice(String memoryId, String profile, DependencyResponse.Target target, String state, String reason, String confirmedAt)
record DependencyLinkRequest(@NotEmpty @Size(max = 200) List<@Valid Item> items)   // Item(revisionId, target, fingerprint)
record DependencyReviewRequest(String action, String expectedVersionId, String expectedFingerprint, Target target)
```

- [ ] **Step 1: Write failing tests**

```java
@Test void aSuggestionCanBeAcceptedListedAndReviewed()   // suggestions -> POST /dependencies -> edit + index -> GET /freshness -> confirm -> empty
@Test void aBulkRequestReportsEachItem()                 // $.results[*].outcome == ["linked","stale"], status 200
@Test void outdatedReviewsAreConflicts()                 // 409
@Test void badInputIsRejected()                          // 201 items, limit 0 and 201, unknown state or action, relink without target: 400
@Test void unknownProfilesAndLinksAreNotFound()          // 404
@Test void aListNeverStatesATotal()                      // no "total" or "count" key
@Test void aChildsLinksAreNotListedOrReviewedThroughItsParent()
// ProfileAuditFilterTests: "dependency.link", "dependency.dismiss", "dependency.review", "dependency.list", "freshness.list",
// "dependency.suggestions" are recorded without request or response bodies
```

- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*DependencyApiTests' --tests '*ProfileAuditFilterTests'`. Expected: FAIL.
- [ ] **Step 3: Implement**, with `ConflictController` as the model. `movedTo` is filled only for `source_missing`. Audit drops these bodies for the reason it drops conflicts': forgetting must purge them.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `Expose links, suggestions and freshness over REST`

---

### Task 8: Recall warns

**Files:**
- Create: `dependency/DependencyText.java`
- Modify: `retrieval/RecallResult.java`, `retrieval/RetrievalService.java`, `api/controller/ProfileController.java`, `shared/.../response/RecallResponse.java`, `cli/.../ProfileRecallCommand.java`
- Test: `dependency/RecallFreshnessTests.java`, the existing CLI recall test

**Interfaces:**
- Produces: `RecallResult.stale()` → `List<Dependency.Link>`; `RecallResponse.freshness` → `List<DependencyResponse.Notice>`, omitted when empty; `static String DependencyText.line(Dependency.Link link)`.
- Exact copy, with the date from `confirmedAt` and the name JSON-quoted:
  - `! Needs review: "com.x.Bar#stop(0)" in "modules/a/src/Bar.java" changed since this was confirmed on 2026-12-29.`
  - `! Needs review: "com.x.Bar#run(1)" in "modules/a/src/Bar.java" is ambiguous since this was confirmed on 2026-12-29.`
  - `! Source missing: "modules/a/src/Bar.java" is no longer there. This was confirmed on 2026-12-29.`
  - `! Needs review: a memory this rests on was corrected or no longer holds. This was confirmed on 2026-12-29.`

- [ ] **Step 1: Write failing tests**

```java
@Test void aChangedDependencyIsReportedWithoutChangingOrderOrScores()
@Test void currentAndUnknownLinksAreSilent()
@Test void theModelNeverSeesAWarning()                    // synthesizeRecall arguments equal with and without the link
@Test void theHookBlockPrintsTheLineUnderItsMemory()
@Test void aRecallWithoutLinksIsByteIdentical()            // JSON has no "freshness" key
@Test void aPastAsOfLeavesCodeFreshnessOutAndSaysSo()      // limitation "Code freshness is omitted for a past time." only when a returned memory has a code link
@Test void aParentRecallNamesTheChildThatOwnsTheLink()
@Test void quotesAndNewlinesInAPathStayInsideTheQuotes()
```

- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*RecallFreshnessTests'`. Expected: FAIL.
- [ ] **Step 3: Implement** beside the disputes code in each file. "Past `asOf`" means the request named one; `knownAsOf` alone uses the observations known then.
- [ ] **Step 4: Run** the same command plus `./gradlew :cli:test --tests '*Recall*'`. Expected: PASS.
- [ ] **Step 5: Commit** `Warn in recall when a memory's support changed`

---

### Task 9: Context and session delivery warn

**Files:**
- Modify: `retrieval/ContextService.java`, `retrieval/ContextRenderer.java`, `retrieval/ContextDeliveries.java`
- Test: `retrieval/ContextRendererTests.java`, `retrieval/ContextDeliveriesTests.java`, `retrieval/ContextApiTests.java`

**Interfaces:**
- Consumes: `MemoryStore.dependencies(Collection, TemporalSnapshot)`, `DependencyText.line`.
- Produces: `record ContextRenderer.Stale(String linkId, String versionId, String state, String fingerprint, String line)`; `Unit` gains `List<Stale> stale` as its last component.

- [ ] **Step 1: Write failing tests**

```java
@Test void aStaleClaimCarriesItsWarningAndLabel()              // " · needs review" in the label, the line below the claim
@Test void aClaimWhoseWarningDoesNotFitIsLeftOut()             // omission "budget"
@Test void moreThanThreeWarningsAreSummed()                    // three lines, then "! 2 more dependencies need review."
@Test void theWarningIsPrintedOncePerMemoryWhenItHasSeveralParts()
@Test void expandingAHandleCarriesTheWarning()
@Test void anUnseenSessionGetsAChangedWarningOnce()            // seen; edit + index -> offered; ack -> all_seen
@Test void reindexingWithoutAChangeRepeatsNothing()            // checkedAt moved, still all_seen
@Test void confirmingOffersTheClaimAgainWithoutTheWarning()
@Test void contextWithoutLinksIsByteIdentical()
```

- [ ] **Step 2: Run** `./gradlew :daemon:test --tests '*Context*'`. Expected: FAIL.
- [ ] **Step 3: Implement.** The label is `needs review` or `source missing`, whichever is worse. Append the stale digest parts in `ContextDeliveries.key` only when `stale` isn't empty.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `Carry freshness warnings in budgeted context`

---

### Task 10: Console

**Files:**
- Create: `console/src/api/dependencies.ts`; `console/src/features/freshness/MemoryDependencies.tsx`, `FreshnessDrawer.tsx`, `SuggestionsDrawer.tsx`, `freshness.module.css`, `freshness.test.tsx`
- Modify: `console/src/api/queries.ts`, `console/src/api/recall.ts`, `console/src/features/memories/MemoryDetail.tsx`, `console/src/features/overview/OverviewPage.tsx`, `console/src/features/recall/RecallPage.tsx`

**Interfaces:**
- Consumes: Task 7's routes and DTOs, `RecallResponse.freshness`.

- [ ] **Step 1: Write failing tests**

```tsx
it('shows the worst state of a memory with its last check')
it('shows no badge for a memory without links')
it('confirms, relinks to the suggested path and detaches')
it('reloads and explains when a review is outdated')            // 409
it('selects every loaded suggestion and reports how many were stale')
it('dismisses selected suggestions')
it('says what accepting means')   // "Accepting means this holds against the code as indexed now, not when it was written."
it('says when only the whole file is compared')
it('links a memory to a supporting memory')
// OverviewPage.test.tsx
it('offers what needs review and hides the card when nothing does')
```

- [ ] **Step 2: Run** `cd console && npm test -- --run freshness OverviewPage`. Expected: FAIL.
- [ ] **Step 3: Implement** with the existing drawer, badge, button and toast components, following `features/conflicts/`. The overview card opens the review list. Suggestions get a separate quiet button and never count as something that needs attention. Every write invalidates `['profile']`.
- [ ] **Step 4: Run** `npm test && npm run typecheck`. Expected: PASS.
- [ ] **Step 5: Commit** `Review freshness and suggested links in the console`

---

### Task 11: Documentation and the full suite

**Files:**
- Create: `docs/roadmap/shipped/knowledge-freshness.md` (structure of `unresolved-conflicts.md`)
- Modify: `docs/roadmap/context-and-knowledge-quality.md`, `docs/roadmap/README.md`, `docs/roadmap/m0-direction-and-groundwork.md`, `docs/roadmap/shipped/session-delivery.md`, `docs/roadmap/shipped/developer-features.md`, `docs/WEB_CONSOLE_REBUILD.md`, `AGENTS.md`

- [ ] **Step 1: Run** `./gradlew test` and `cd console && npm test`. Expected: PASS. `HarvestRunServiceTests.cancellationEndsTheRunAndTheProcess` is a known load-sensitive flake: if it alone fails, re-run that class and report it.
- [ ] **Step 2: Write the docs.** Mark design 04 implemented; drop freshness from session delivery's open work; carry over the spec's limits. In `AGENTS.md` add one "Key design constraints" bullet (person-confirmed links, state compared at read time, absence only from a complete scan, warnings part of the delivery digest) and the six routes.
- [ ] **Step 3: Check** that every relative link in the changed documents resolves.
- [ ] **Step 4: Commit** `Document knowledge freshness`
