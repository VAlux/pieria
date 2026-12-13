# Model Slots, Saved Providers and Fallback — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace the single file-configured LLM provider with saved providers in the daemon's database, three model slots (small, big, embedding) that each have a primary and an optional fallback, live switching, automatic fallback on transient failures, and a record of which model produced each stored asset.

**Architecture:** A new `dev.alvo.pieria.model.slots` package holds the slot domain, a `ModelSlots` runtime router (per-slot snapshot, fallback state machine, forced-role binding) and a `ModelSlotRegistry` service backed by a `SqliteProviderRepository`. `OpenAiModelGateway` calls every model through `ModelSlots` instead of fixed beans. The `InferenceUsageAccumulator`, already bound on every worker thread for usage, also records which slot member served each call, and that gives both per-model spend and provenance stamps. When the provider table is empty, a `DefaultProviderSeeder` creates the shipped local-Ollama provider and slot primaries.

**Tech Stack:** Java 25, Spring Boot 4.0.6, Spring AI 2.0.0-M6 (`OpenAiChatModel` over the `com.openai` SDK), SQLite + Flyway, JUnit 5 + AssertJ, picocli (CLI), React + TypeScript + Vite + Vitest (console).

**Spec:** `docs/superpowers/specs/2026-12-11-model-slots-and-fallback-design.md`

**Overrides to the spec (user decision, 2026-12-13): no backward compatibility.** Pieria has no users yet. Wherever the spec describes keeping old installs working, this plan drops it:
- The old `pieria.provider.*`/`pieria.model.*` keys are not imported and `pieria.properties` is not rewritten. They are simply no longer read.
- Inference usage counters and vector-index identities are not carried over; the old usage table is dropped, and the first start re-embeds everything once.
- Existing wiki versions are not re-stamped and get no rendering alias; they show "rendering changed" once and carry no `generatedBy`.
- No old response fields are kept alongside new ones.

Task 15 also removes the compatibility layers already in the codebase.

## Global Constraints

- Slots are exactly `small`, `big`, `embedding` (wire form, lower case); roles are exactly `primary`, `fallback`.
- One primary per slot (always present) and at most one fallback; a fallback has no fallback.
- Dialects stay `openai` and `azure`.
- Everything is daemon-wide; no per-profile slot or provider settings.
- Fallback triggers only when `ModelFailures.isTransient` is true **after** `ModelCallRetry` has exhausted its attempts on the primary. 400/422, 401/403, 404 and unknown host never switch.
- Cooldown: the 429's `Retry-After` when present (seconds or HTTP-date), capped at 24 hours, else `pieria.model.fallback.cooldown` (default `5m`). State is in memory only.
- Provider/model config removed from the file config: `pieria.provider.*`, `pieria.model.extraction-model`, `synthesis-model`, `embedding`, `embedding-dimension`, `max-concurrent-structured-calls`, `reasoning.disabled-effort`, `reasoning.enabled-effort`, `pieria.stats.spend.*`. Retry, reasoning on/off switches and wiki timeouts stay.
- No compatibility layers anywhere: no legacy-key readers, data carry-over, deprecated fields, aliases or redirects. When a task would need one, delete the old thing instead.
- First-start seed (provider table empty) uses today's shipped values: base URL `http://127.0.0.1:11434`, API key `ollama`, name `ollama`, dialect `openai`, API version `2024-10-21`, small `qwen3.5:9b-mlx`, big `gemma4:12b-mlx`, embedding `mxbai-embed-large`, width `1024`, max concurrent calls `8`, disabled effort `none`, enabled effort empty, prices `0.0`.
- An embedding fallback must have the same model name and recorded width as the primary it backs; the router never serves an embedding member that differs from the running index identity.
- API keys are write-only: never in a response, log line, exception message, status payload, export, or `toString()`. A saved key is only sent to that provider's own base URL.
- A model change never marks an asset stale or regenerates it by itself; stored assets carry `generated_by` (slot, role, provider name, model).
- No test seams in production code; tests go through public constructors and public surfaces (see AGENTS.md). Model gateways in tests use fakes; CI has no Ollama or network.
- Cross-module utilities belong in `modules/shared/.../tools` (`.claude/rules/utility-code-placement.md`); `Optional` only as a return type (`.claude/rules/java-optional-usage.md`).
- `./gradlew test` passes before every commit. Never run `nativeCompile`, `nativeDist` or `deployLocal`.

## Review Focus

1. **A secret in a record's `toString()`.** `ProviderConnection` is a record, and records print every component, so a key could reach logs through string concatenation or a failed assertion. Expected: `toString()` shows `apiKey=***`. Pinned in Task 1.
2. **`Retry-After` as an HTTP-date, as garbage, or as a day.** Daily quotas send large values or dates. Expected: both forms parse, garbage falls back to the configured cooldown, and anything over 24h is capped. Pinned in Task 3.
3. **Saving a slot while it is cooling down on its fallback, or while a call is in flight.** Expected: in-flight calls finish on the clients they started with, and the new snapshot starts on its primary with the fallback state cleared. Pinned in Task 3.
4. **Changing a saved provider's base URL without re-entering its key.** Keeping the stored key would send it to a new host. Expected: 400 `api_key_required`, and the stored key is never sent to the new URL. Pinned in Task 6.
5. **Primary and fallback on the same provider** (a different model on the same rate-limited account). Expected: the fallback is tried once per call, and when both fail the error names both members, without a loop. Pinned in Task 3.

---

## File Structure

New, daemon (`modules/daemon/src/main/java/dev/alvo/pieria/model/slots/`):
- `Slot.java`, `SlotRole.java`, `ProviderDialect.java`: enums with `wire()` / `fromWire(String)`.
- `ProviderConnection.java`, `ModelAssignment.java`, `ServedBy.java`: records.
- `SlotMember.java`, `SlotSnapshot.java`, `SlotState.java`: runtime records.
- `ModelRoleOverride.java`: thread-bound forced role.
- `ModelSlots.java`: router and fallback state machine.
- `SlotMemberFactory.java`: builds clients for an assignment.
- `SlotExhaustedException.java`: both members failed.
- `ProviderRepository.java`, `StoredAssignment.java`: persistence port and record.
- `ModelSlotRegistry.java`: CRUD, validation, install, pending embedding.
- `DefaultProviderSeeder.java`: creates the shipped local-Ollama provider when none exist.
- `ProviderInUseException.java`, `SlotValidationException.java`.

New, daemon storage: `storage/SqliteProviderRepository.java`.
New, daemon API: `api/controller/ModelSlotsController.java`.
New migrations: `V17__model_slots.sql`, `V18__generated_by.sql`.
New, shared: `api/request/ProviderRequest.java`, `SlotAssignmentRequest.java`, `SlotUpdateRequest.java`, `ModelTestRequest.java`; `api/response/ProviderResponse.java`, `SlotsResponse.java`, `SlotUpdateResponse.java`, `GeneratedBy.java`; `client/ModelsClient.java`.
New, CLI: `cli/command/models/ModelsCommand.java` plus subcommands.
New, console: `console/src/api/models.ts`, `console/src/features/models/ModelsPage.tsx` (+ test, css module).
New, docs: `docs/phases/phase-21-model-slots.md`.
New, eval: `modules/eval/src/main/java/dev/alvo/pieria/evaluation/EvalModels.java`.

Removed: `config/ProviderEnvironmentPostProcessor.java` (+ its tests and `spring.factories` entry), `config/LegacyReminiscenceKeysPostProcessor.java` (Task 15), `model/ModelGatewayConfig.java`, `model/ProviderModelConfig.java`, `api/controller/ProviderTestController.java`, `shared/.../ProviderTestRequest.java`.

---

### Task 1: Slot domain types and provider-agnostic client construction

**Files:**
- Create: `modules/daemon/src/main/java/dev/alvo/pieria/model/slots/{Slot,SlotRole,ProviderDialect,ProviderConnection,ModelAssignment,ServedBy}.java`
- Create: `modules/shared/src/main/java/dev/alvo/pieria/tools/ProviderUrls.java`
- Modify: `modules/daemon/src/main/java/dev/alvo/pieria/model/provider/{ModelProviderAdapter,OllamaModelProviderAdapter,AzureModelProviderAdapter}.java`: take `ProviderConnection` instead of `PieriaProperties.Provider`.
- Test: `modules/daemon/src/test/java/dev/alvo/pieria/model/slots/SlotTypesTests.java`, `modules/shared/src/test/java/dev/alvo/pieria/tools/ProviderUrlsTests.java`

**Interfaces:**
- Produces:
  - `enum Slot { SMALL, BIG, EMBEDDING; String wire(); static Slot fromWire(String) }`. `fromWire` throws `IllegalArgumentException` on unknown values.
  - `enum SlotRole { PRIMARY, FALLBACK; String wire(); static SlotRole fromWire(String) }`
  - `enum ProviderDialect { OPENAI, AZURE; String wire(); static ProviderDialect fromWire(String) }`
  - `record ProviderConnection(String id, String name, ProviderDialect dialect, String baseUrl, String apiKey, String apiVersion, int maxConcurrentCalls)`, with `boolean isLoopback()` and `toString()` printing `apiKey=***`.
  - `record ModelAssignment(Slot slot, SlotRole role, String providerId, String model, String disabledEffort, String enabledEffort, double inputPricePerMillion, double outputPricePerMillion, Integer embeddingDimension)`, with `double cost(long promptTokens, long completionTokens)`.
  - `record ServedBy(Slot slot, SlotRole role, String providerName, String model)`, with `Map<String,String> toPayload()` (keys `slot`, `role`, `provider`, `model`).
  - `ProviderUrls.openAiBase(String baseUrl): String` strips trailing `/` and appends `/v1` unless already present. `ProviderUrls.isLoopback(String baseUrl): boolean` is true for `localhost`, `127.0.0.0/8` and `::1`.
  - `ModelProviderAdapter.buildSyncClient(ProviderConnection)`, `buildAsyncClient(ProviderConnection)`, `availableModels(ProviderConnection)`, `chatOptions(String stage, String model, PieriaProperties.Model.Reasoning reasoning)` (unchanged).

- [ ] **Step 1: Write the failing tests**

```java
@Test void providerConnectionNeverPrintsItsKey() {
  var p = new ProviderConnection("id1", "remote", ProviderDialect.OPENAI, "https://api.example.com", "sk-secret", "2024-10-21", 24);
  assertThat(p.toString()).doesNotContain("sk-secret").contains("apiKey=***");
}
@Test void wireFormsRoundTrip() {
  assertThat(Slot.fromWire("small")).isEqualTo(Slot.SMALL);
  assertThat(SlotRole.FALLBACK.wire()).isEqualTo("fallback");
  assertThatThrownBy(() -> Slot.fromWire("medium")).isInstanceOf(IllegalArgumentException.class);
}
@Test void costIsPerMillionTokens() {
  var a = new ModelAssignment(Slot.BIG, SlotRole.PRIMARY, "p", "m", "none", "", 2.0, 8.0, null);
  assertThat(a.cost(1_000_000, 500_000)).isEqualTo(6.0);
}
// ProviderUrlsTests: port every case of ProviderEnvironmentPostProcessorTests that asserts the wired
// base URL, e.g.
@Test void appendsV1Once() {
  assertThat(ProviderUrls.openAiBase("http://127.0.0.1:11434/")).isEqualTo("http://127.0.0.1:11434/v1");
  assertThat(ProviderUrls.openAiBase("https://x/v1")).isEqualTo("https://x/v1");
}
@Test void loopbackHosts() {
  assertThat(ProviderUrls.isLoopback("http://localhost:11434")).isTrue();
  assertThat(ProviderUrls.isLoopback("http://127.0.0.2")).isTrue();
  assertThat(ProviderUrls.isLoopback("http://[::1]:8080")).isTrue();
  assertThat(ProviderUrls.isLoopback("https://api.openai.com")).isFalse();
}
```

- [ ] **Step 2: Run them and confirm they fail.** `./gradlew :daemon:test --tests '*SlotTypesTests' :shared:test --tests '*ProviderUrlsTests'` should fail to compile.
- [ ] **Step 3: Implement the types and `ProviderUrls`, then switch the adapters to `ProviderConnection`.** The OpenAI adapter uses `ProviderUrls.openAiBase`; the Azure adapter passes the URL through unchanged with the Foundry service version from `apiVersion`. That is today's `ProviderEnvironmentPostProcessor` behaviour, now applied at client construction. Keep the old call sites compiling by temporarily adapting `PieriaProperties.Provider` → `ProviderConnection` at the two config classes; Task 5 deletes them.
- [ ] **Step 4: Run `./gradlew :daemon:test :shared:test` and confirm it passes.**
- [ ] **Step 5: Commit:** `git commit -m "Add slot domain types and build provider clients from a ProviderConnection"`

---

### Task 2: Provider and slot storage

**Files:**
- Create: `modules/daemon/src/main/resources/db/migration/V17__model_slots.sql`
- Create: `model/slots/{ProviderRepository,StoredAssignment}.java`, `storage/SqliteProviderRepository.java`
- Test: `modules/daemon/src/test/java/dev/alvo/pieria/storage/SqliteProviderRepositoryTests.java`

**Interfaces:**
- Produces:
  - Tables:
    - `providers(id TEXT PK, name TEXT UNIQUE NOT NULL, dialect, base_url, api_key, api_version, max_concurrent_calls INTEGER, created_at, updated_at)`
    - `slot_assignments(slot, role, state CHECK(state IN ('running','pending')), provider_id REFERENCES providers(id), model, disabled_effort, enabled_effort, input_price, output_price, embedding_dimension, updated_at, PRIMARY KEY(slot, role, state))`
    - `profile_inference_spend(profile_id REFERENCES profiles(id) ON DELETE CASCADE, tier, role, provider_name, model, calls, prompt_tokens, completion_tokens, cost REAL NOT NULL DEFAULT 0, updated_at, PRIMARY KEY(profile_id, tier, role, provider_name, model))`. The migration drops `profile_inference_usage` and copies nothing.
  - `record StoredAssignment(ModelAssignment assignment, boolean pending)`
  - `interface ProviderRepository`:
    - `boolean hasProviders()`
    - `List<ProviderConnection> providers()`
    - `Optional<ProviderConnection> provider(String id)`
    - `ProviderConnection insertProvider(ProviderConnection p)` (generates `id` when null)
    - `ProviderConnection updateProvider(ProviderConnection p)`
    - `void deleteProvider(String id)`
    - `List<StoredAssignment> assignments()`
    - `void putAssignment(ModelAssignment a, boolean pending)`
    - `void removeAssignment(Slot slot, SlotRole role, boolean pending)`
    - `boolean promotePending()`: moves pending rows to running in one transaction; true when any moved
    - `void seed(ProviderConnection provider, List<ModelAssignment> primaries)`: one transaction.
  - `SqliteProviderRepository` is a `@Repository` over `JdbcClient`, following the style of `SqliteSleepStore`/`SqliteImportanceStore`.

- [ ] **Step 1: Write the failing tests** (against a migrated temp SQLite DB, as the existing `Sqlite*Tests` do):
  - `insertThenReadRoundTripsEveryField` (the API key included, since the repository is internal)
  - `providerNamesAreUnique`: a second insert with the same name throws.
  - `pendingAndRunningAssignmentsCoexistAndPromote`: put a running EMBEDDING primary `mxbai/1024` and a pending one `nomic/768`; `promotePending()` returns true, after which `assignments()` holds one running EMBEDDING primary with model `nomic`, and a second call returns false.
  - `seedIsAtomic`: `seed` with an assignment that references an unknown provider id leaves no provider row behind.
- [ ] **Step 2: Run `./gradlew :daemon:test --tests '*SqliteProviderRepositoryTests'` and confirm it fails.**
- [ ] **Step 3: Write the migration and implement `SqliteProviderRepository`.**
- [ ] **Step 4: Run it again and confirm it passes.** Then run the full `./gradlew :daemon:test`: anything still reading `profile_inference_usage` fails, and Task 4 owns that change, so in this task point `SqliteMemoryStore.recordInferenceUsage`/`inferenceUsage` at `profile_inference_spend`, aggregating by tier with `provider_name=''`, `role='primary'` and `cost=0`, until Task 4 replaces it.
- [ ] **Step 5: Commit:** `git commit -m "Store providers, slot assignments and per-model spend in SQLite"`

---

### Task 3: `ModelSlots` router and fallback state machine

**Files:**
- Create: `model/slots/{SlotMember,SlotSnapshot,SlotState,ModelRoleOverride,ModelSlots,SlotExhaustedException}.java`
- Modify: `model/ModelFailures.java` (add `retryAfter`), `config/PieriaProperties.java` (add `Model.Fallback(Duration cooldown)`, default `5m`), `resources/application.properties` and `config/pieria-default.properties` (document `pieria.model.fallback.cooldown=5m`), `resources/config/config-schema.json` (live-tier `duration` entry)
- Modify: `model/usage/InferenceUsageAccumulator.java` (add `recordServed(ServedBy)` and `Set<ServedBy> servedBy(Slot)`)
- Test: `model/slots/ModelSlotsTests.java`, `model/ModelFailuresTests.java`

**Interfaces:**
- Consumes: Task 1 types; `ModelCallRetry`, `ModelFailures.isTransient/describe`, `StructuredCallLimiter`, `InferenceUsageSink.current()`.
- Produces:
  - `record SlotMember(ServedBy servedBy, ModelAssignment assignment, ProviderConnection provider, ModelProviderAdapter adapter, ChatClient chat, ChatClient wikiChat, EmbeddingModel embedding)`. `embedding` is non-null only for EMBEDDING; `chat`/`wikiChat` are non-null only for chat slots.
  - `record SlotSnapshot(Slot slot, SlotMember primary, SlotMember fallback)`, where `fallback` may be null.
  - `record SlotState(Slot slot, ServedBy primary, ServedBy fallback, SlotRole serving, Instant since, Instant cooldownUntil, String lastSwitchReason)`
  - `final class ModelRoleOverride { static Binding force(SlotRole role); static SlotRole current(); interface Binding extends AutoCloseable { void close(); } }`, a ThreadLocal bound the same way as `InferenceUsageSink`. `current()` returns null when nothing is bound.
  - `ModelFailures.retryAfter(Throwable t): Optional<Duration>` reads the `retry-after` header of the first `OpenAIServiceException` in the cause chain, as integer seconds or an RFC 1123 date measured against now; anything else is empty.
  - `class SlotExhaustedException extends RuntimeException`. Message: `"<slot> slot: primary <provider>/<model> failed (<describe>); fallback <provider>/<model> failed (<describe>)"`, with the fallback failure as cause. It never contains a URL or key.
  - `@Component class ModelSlots`:
    - `ModelSlots(PieriaProperties properties, Clock clock)`: a `Clock` bean is added (`Clock.systemUTC()`) if none exists.
    - `void install(SlotSnapshot snapshot)`: atomic swap; resets that slot's fallback state to serving primary.
    - `SlotSnapshot snapshot(Slot slot)`
    - `<T> T call(Slot slot, String stage, Function<SlotMember, T> call)`
    - `<T> T callStructured(Slot slot, String stage, Function<SlotMember, T> call)`: same, but each attempt runs inside the member's provider limiter.
    - `List<SlotState> states()`
  - `InferenceUsageAccumulator.recordServed(ServedBy)` and `Set<ServedBy> servedBy(Slot slot)` (insertion-ordered, thread-safe).

`call` algorithm (the tests do not fully determine it, so it is spelled out here):

```
snap = snapshot(slot)   // read once; in-flight calls keep this snapshot
forced = ModelRoleOverride.current()
if forced == FALLBACK: require snap.fallback != null else throw IllegalStateException("<slot> has no fallback")
member = forced != null ? memberFor(forced)
       : (state.cooldownUntil != null && now < cooldownUntil && snap.fallback != null) ? snap.fallback : snap.primary
try   result = retry.execute(stage, () -> call.apply(member)); recordServed(member); on success of primary after cooldown → state = primary, log WARN "returned to primary"
catch e:
  if forced != null || member is fallback || snap.fallback == null || !isTransient(e): rethrow (fallback failure after a primary failure → SlotExhaustedException)
  state = fallback, since=now, cooldownUntil = now + min(24h, retryAfter(e).orElse(cooldown)), reason = describe(e); log WARN switch
  try result = retry.execute(stage, () -> call.apply(snap.fallback)); recordServed(snap.fallback)
  catch f: throw new SlotExhaustedException(...)
```
The state lives in a per-slot `AtomicReference`; a state update is ignored when the snapshot it belongs to has since been replaced (compare snapshot identity), so a save during a call cannot resurrect old state. `recordServed` goes to `InferenceUsageSink.current()`.

- [ ] **Step 1: Write the failing tests.** Members are built over a fake `ChatModel` that throws a scripted sequence (build exceptions as `ModelFailuresTests` does: `RateLimitException.builder().headers(Headers.builder().put("retry-after","30").build()).build()`). The policy is `Retry(1, 0, 0, 1.0, 0)` and the cooldown is `5m`, using a mutable test `Clock`.
  - `transientPrimaryFailureCompletesOnFallback`: primary throws 429; the result comes from the fallback; `states()` shows `serving=FALLBACK`, with `cooldownUntil = now+30s` from Retry-After.
  - `staysOnFallbackDuringCooldownAndReturnsAfter`: during the next call before the cooldown the primary is not invoked; after the clock moves 31s the primary is invoked, and on success `serving=PRIMARY`.
  - `deterministicFailureNeverSwitches`: 401, 404 and 400 rethrow; the fallback is never invoked.
  - `noFallbackRethrowsAsToday`: 429 with no fallback rethrows the original exception.
  - `bothFailNamesBoth` (Review Focus 5): primary and fallback on the **same** provider both return 429; this throws `SlotExhaustedException` whose message contains both model names, and the fallback is invoked exactly once.
  - `forcedFallbackDoesNotUsePrimary` and `forcedPrimaryDoesNotUseFallback`: with `ModelRoleOverride.force(...)` the failure propagates and the other member is never invoked.
  - `forcedFallbackWithoutFallbackFails`: `IllegalStateException`.
  - `installResetsFallbackStateAndInFlightCallsFinishOnOldSnapshot` (Review Focus 3): call A blocks in the fallback; `install(newSnapshot)` runs; A completes with the old fallback's answer; `states()` shows `serving=PRIMARY` for the new snapshot, and A's completion does not overwrite it.
  - `servedMemberIsRecorded`: inside `InferenceUsageSink.bind(acc)`, `acc.servedBy(Slot.SMALL)` contains the fallback's `ServedBy` after a switch.
  - In `ModelFailuresTests` (Review Focus 2): `retryAfterSeconds` (`"30"` → 30s), `retryAfterHttpDate`, `retryAfterGarbageIsEmpty`. In `ModelSlotsTests`, `retryAfterCappedAt24h`: `"172800"` → `cooldownUntil = now+24h`.
- [ ] **Step 2: Run `./gradlew :daemon:test --tests '*ModelSlotsTests' --tests '*ModelFailuresTests'` and confirm it fails.**
- [ ] **Step 3: Implement it per the algorithm above.**
- [ ] **Step 4: Run it again and confirm it passes.**
- [ ] **Step 5: Commit:** `git commit -m "Route model calls through slots with a fallback on transient failures"`

---

### Task 4: Usage and spend per serving model

**Files:**
- Modify: `model/usage/InferenceUsageAccumulator.java`, `model/usage/` (add `UsageLine.java`)
- Modify: `storage/MemoryStore.java`, `storage/SqliteMemoryStore.java` (`recordInferenceUsage`, `inferenceUsage`)
- Modify: `profile/ProfileStatsService.java` (`spendOf`), the stats response DTO in `modules/shared` it maps to, and `cli/command/profile/ProfileStatsCommand.java`
- Modify: callers `ingestion/IngestionService.java`, `cluster/ClusterGenerationService.java`, `wiki/WikiWorker.java`, `wiki/WikiService.java`
- Test: `model/usage/InferenceUsageAccumulatorTests.java` (extend), `profile/ProfileStatsServiceTests.java` (extend), the CLI stats command test

**Interfaces:**
- Consumes: `ServedBy`, `ModelAssignment.cost` (Task 1).
- Produces:
  - `record UsageLine(InferenceTier tier, ServedBy servedBy, TierUsage usage, double cost)`
  - `InferenceUsageAccumulator.add(InferenceTier tier, ServedBy servedBy, long prompt, long completion, long calls, double cost)` **replaces** `add(InferenceTier, long, long, long)`, which is deleted (Task 5 updates its gateway callers; in this task, pass the member at every existing caller or a test `ServedBy`). `snapshot()` stays per tier, because the cluster validation JSON uses it.
  - `List<UsageLine> InferenceUsageAccumulator.lines()`
  - `MemoryStore.recordInferenceUsage(String profileId, List<UsageLine> lines)`: upserts `profile_inference_spend` adding `cost`. `servedBy` is never null.
  - `List<UsageLine> MemoryStore.inferenceUsage(String profileId)`
  - `ProfileStatsService.TierSpendView(String tier, long calls, long promptTokens, long completionTokens, double cost, List<ModelSpendView> models)`
  - `ProfileStatsService.ModelSpendView(String role, String provider, String model, long calls, long promptTokens, long completionTokens, double cost)`
  - `costAvailable` is true when any stored cost > 0.

- [ ] **Step 1: Write the failing tests:**
  - `linesKeepMembersApart`: two adds on SYNTHESIS for primary and fallback produce two lines, each with its own cost.
  - `spendIsPricedAtRecordTime`: record a line with cost 6.0, then read stats; `tiers[synthesis].cost == 6.0` and `models` has one entry with provider and model. No price config is consulted.
  - `profileStatsPrintsPerModelBreakdown` in the CLI test, using the existing localhost-stub pattern.
- [ ] **Step 2: Run the tests and confirm they fail.**
- [ ] **Step 3: Implement it, and update the four callers to `store.recordInferenceUsage(profileId, usage.lines())`.** Remove the reads of `properties.stats().spend()`.
- [ ] **Step 4: Run `./gradlew :daemon:test :cli:test` and confirm it passes.**
- [ ] **Step 5: Commit:** `git commit -m "Record inference spend per serving model, priced when the call is recorded"`

---

### Task 5: Gateway on slots; remove the fixed provider beans

**Files:**
- Modify: `model/OpenAiModelGateway.java`
- Create: `model/slots/SlotMemberFactory.java`
- Delete: `model/ModelGatewayConfig.java`, `model/ProviderModelConfig.java`
- Create (test support): `modules/daemon/src/test/java/dev/alvo/pieria/model/slots/TestSlots.java`
- Modify: every test that constructs `OpenAiModelGateway` (`OpenAiModelGateway*Tests`, `WikiModelGatewayTests`, `ModelGatewayEmbedAllTests` and so on) to use `TestSlots`
- Test: `model/OpenAiModelGatewaySlotsTests.java`

**Interfaces:**
- Consumes: `ModelSlots.call/callStructured`, `SlotMember`, `InferenceUsageAccumulator.add(tier, servedBy, …)`.
- Produces:
  - `OpenAiModelGateway(ModelSlots slots, PieriaProperties properties)`
  - `@Component SlotMemberFactory(PieriaProperties properties)`, with `SlotMember build(ModelAssignment assignment, ProviderConnection provider)`. It builds `OpenAiChatModel` with default option `model(assignment.model())`, and the wiki client exactly as `ModelGatewayConfig.wikiChatClient` does today (`maxRetries(0)`, `timeout(wiki.timeoutSeconds)`); for EMBEDDING it builds `OpenAiEmbeddingModel` as `ProviderModelConfig` does.
  - Reasoning options per call: `member.adapter().chatOptions(stage, member.assignment().model(), reasoningFor(member))`, where `reasoningFor` takes `structured`/`synthesis`/`stages` from `properties.model().reasoning()` and `disabledEffort`/`enabledEffort` from the assignment.
  - Token logging and accounting: `InferenceUsageSink.current().add(InferenceTier.forStage(stage), member.servedBy(), prompt, completion, 1, member.assignment().cost(prompt, completion))`.
  - `isExtractionModelUsable()` is true if the SMALL primary or its fallback lists its model (`adapter.availableModels(provider)`, or reachability when `!adapter.listsModels()`). `extractionModelName()` returns the SMALL primary model. `isModelProviderReachable()` checks the SMALL primary's provider. `availableModels()` lists the SMALL primary's provider.
  - `TestSlots` (test sources only): `static ModelSlots of(ChatClient small, ChatClient big, EmbeddingModel embedding)` builds `ModelSlots` through its public constructor and `install`s three primary-only snapshots with models `extract-model`, `synth-model`, `embed`.

Routing map (each stage label is unchanged):

| Gateway path | Slot | Method |
|---|---|---|
| `callExtractionEntity`, `callExtractionText`, `extractUnified` | SMALL | `callStructured` |
| `rerankCandidates`, `analyzeQuery`, `assessImportance`, `classifyConflicts`, cluster validators, trace recipes, graph | SMALL | `call` (as today: outside the limiter where today's code is) |
| `synthesizeRecall`, `summarizeCode`, `callSynthesisText`, `synthesizeCluster`, judges | BIG | `call` on `member.chat()` |
| `synthesizeWiki` | BIG | `call` on `member.wikiChat()` |
| `embed`, `embedAll` | EMBEDDING | `call` on `member.embedding()` |

The limiter keeps today's scope: only the call sites that use `structuredCalls.execute` today switch to `callStructured`.

- [ ] **Step 1: Write the failing tests in `OpenAiModelGatewaySlotsTests`:**
  - `synthesisFallsBackOnRateLimit`: BIG primary fake throws 429 and the fallback answers `"from fallback"`; `synthesizeRecall` returns it.
  - `usageIsAttributedToServingMember`: inside `InferenceUsageSink.bind(acc)`, `acc.lines()` holds one SYNTHESIS line whose `servedBy.role == FALLBACK`.
  - `reasoningEffortComesFromAssignment`: assignment `disabledEffort="minimal"`, and the captured options' reasoning effort is `minimal`. Use the capture approach of `OpenAiModelGatewayReasoningTests`.
  - `structuredCallsShareTheProviderLimiter`: two SMALL members on the same provider with `maxConcurrentCalls=1` never overlap. Use the blocking fake of `StructuredCallLimiterTests`.
- [ ] **Step 2: Run them and confirm they fail.**
- [ ] **Step 3: Rewire the gateway, add `SlotMemberFactory`, and delete the two config classes.** Temporarily install snapshots built from the still-present `PieriaProperties.provider()/model()` in a `@Bean`-free `@Component` bootstrapper (`model/slots/InterimSlotsInstaller`) so the daemon context still starts; Task 6 deletes it.
- [ ] **Step 4: Run `./gradlew :daemon:test` and confirm everything passes.** Every pre-existing gateway test must pass unchanged in its assertions, edited only to construct through `TestSlots`.
- [ ] **Step 5: Commit:** `git commit -m "Call every model through its slot and drop the fixed provider beans"`

---

### Task 6: Registry, first-start seed, and removing provider settings from the file config

**Files:**
- Create: `model/slots/{ModelSlotRegistry,DefaultProviderSeeder,ProviderInUseException,SlotValidationException}.java`
- Delete: `model/slots/InterimSlotsInstaller.java`, `config/ProviderEnvironmentPostProcessor.java` (+ `ProviderEnvironmentPostProcessorTests`) and its line in `META-INF/spring.factories`
- Modify: `config/PieriaProperties.java` (remove `Provider`, `provider()`, `Model.extractionModel/synthesisModel/embedding/embeddingDimension/maxConcurrentStructuredCalls`, `Reasoning.disabledEffort/enabledEffort`, `Stats.spend`/`TierPrice`), `resources/application.properties`, `resources/config/pieria-default.properties`, `resources/config/config-schema.json`, `config/DaemonNativeHints.java` (drop the post-processor entry), `config/GlobalConfigService.java` (if it lists provider keys), `setup/BootstrapService.java` (log slot primaries)
- Modify: `model/ProviderProbeService.java` to `probe(ProviderConnection provider, Slot slot, String model): TierResult`
- Test: `model/slots/ModelSlotRegistryTests.java`, `model/slots/DefaultProviderSeederTests.java`, `config/GlobalConfigServiceTests.java` and `api/GlobalConfigApiTests.java` (drop provider-key cases), `model/ProviderProbeServiceTests.java`

**Interfaces:**
- Consumes: `ProviderRepository` (Task 2), `ModelSlots.install` (Task 3), `SlotMemberFactory` (Task 5), `ProviderProbeService`.
- Produces:
  - `@Component DefaultProviderSeeder(ProviderRepository repo)`, with `void seedIfEmpty()`. When `!repo.hasProviders()`, it calls `repo.seed(...)` with one provider and three running primaries from the Global Constraints first-start values. It reads no properties and logs one INFO line.
  - `@Service ModelSlotRegistry(ProviderRepository repo, SlotMemberFactory factory, ModelSlots slots, DefaultProviderSeeder seeder, ProviderProbeService probe)`:
    - `@PostConstruct void start()` runs `seeder.seedIfEmpty()`, then records the running EMBEDDING spec, runs `promotedThisStart = repo.promotePending()` and calls `installAll()`. Seeding failure throws `IllegalStateException("could not create the initial model provider: …")`, which stops startup.
    - `List<ProviderConnection> providers()`
    - `Map<String, List<String>> usage()`: provider id → `"small primary"`, …
    - `ProviderConnection createProvider(ProviderConnection draft)`
    - `ProviderConnection updateProvider(String id, ProviderConnection draft)`: a null/blank `apiKey` keeps the stored key **only when the base URL is unchanged**. A changed URL without a key throws `SlotValidationException("api_key_required: enter the API key for the new base URL")`, unless the stored key is blank or the new URL is loopback. It re-installs every slot using the provider.
    - `void deleteProvider(String id)` throws `ProviderInUseException(List<String> slots)` when referenced.
    - `SlotUpdate updateSlot(Slot slot, ModelAssignment primary, ModelAssignment fallback, boolean clearFallback, boolean acknowledgeReembed)`, where `record SlotUpdate(boolean restartRequired)`.
    - `EmbeddingSpec runningEmbedding()`, where `record EmbeddingSpec(String model, int dimension, ProviderConnection provider)`.
    - `EmbeddingSpec previousEmbeddingIfPromoted()`: the spec that was running before a pending change was promoted at this start; null otherwise.
    - `boolean anyRemote()`: any running or pending assignment whose provider is not loopback.
  - Validation in `updateSlot`, each failure a `SlotValidationException(String message)`:
    - the provider exists
    - the model is non-blank
    - chat slots ignore `embeddingDimension`
    - an EMBEDDING assignment is probed and its width recorded; a probe failure rejects the save
    - an EMBEDDING fallback must equal the effective primary (pending if one exists, else running) in model and width
    - a new EMBEDDING primary with a different model or width needs `acknowledgeReembed`, otherwise `SlotValidationException("changing the embedding model re-embeds every memory; acknowledge to continue")`. It is stored **pending** together with the fallback in the same request, and an existing running fallback that would not match is rejected unless that request also replaces or clears the fallback. The result is `restartRequired=true`.
    - an EMBEDDING primary on another provider with the same model and width is stored running and installed live
  - `installAll()` builds each slot from its **running** assignments. The serving guard means that, for EMBEDDING, a member whose model or width differs from `runningEmbedding()` is not installed (the slot is installed without that fallback, logged at WARN).

- [ ] **Step 1: Write the failing tests:**
  - `DefaultProviderSeederTests`:
    - `freshInstallSeedsShippedDefaults`: one provider named `ollama` at `http://127.0.0.1:11434`, the three default models, EMBEDDING width 1024, max concurrent 8.
    - `doesNothingWhenProvidersExist`
    - `ignoresOldProviderKeys`: an environment with `pieria.provider.base-url=https://x` still seeds the local default.
  - `ModelSlotRegistryTests` (fake probe via a localhost `HttpServer` serving `/v1/embeddings`, the same approach as `ProviderProbeServiceTests`):
    - `deleteInUseProviderIsRefused`
    - `updateKeepsKeyWhenBlank`
    - `changingBaseUrlWithoutKeyIsRejected` (Review Focus 4)
    - `embeddingFallbackMustMatchModelAndWidth`
    - `embeddingModelChangeNeedsAcknowledgement`
    - `acknowledgedEmbeddingChangeIsPendingAndRequiresRestart`: the running embedding is unchanged and `restartRequired` is true.
    - `pendingPromotedOnNextStart`: a new registry over the same DB has `previousEmbeddingIfPromoted()` non-null.
    - `smallSlotSwitchIsLive`: after `updateSlot(SMALL, …)`, `slots.snapshot(SMALL).primary().servedBy().model()` is the new model.
    - `anyRemoteCountsFallbacks`: a loopback primary plus a remote fallback is true.
  - `ProviderProbeServiceTests`: `savedKeyOnlyGoesToItsOwnHost` (keep the existing safety rule) and `embeddingProbeReportsWidth`.
- [ ] **Step 2: Run them and confirm they fail.**
- [ ] **Step 3: Implement the registry and seeder, delete the interim installer and post-processor, and remove the properties** (with their comments in both `.properties` files). Fix compile errors at every old `properties.provider()`/`properties.model().<moved>()` reader. Tasks 7–8 finish the semantic changes for the vector index, status, harvest and eval; here, make each one compile by reading from `ModelSlotRegistry`.
- [ ] **Step 4: Run `./gradlew :daemon:test :eval:test` and confirm it passes.** Then run `./gradlew :daemon:compileJava`, and `grep -rn "pieria.provider\|extraction-model\|synthesis-model" modules/*/src/main` should match nothing.
- [ ] **Step 5: Commit:** `git commit -m "Keep providers and slots in the database and drop provider settings from the config file"`

---

### Task 7: Vector index identity and pending embedding changes

**Files:**
- Modify: `storage/SqliteVectorIndex.java`
- Test: `storage/SqliteMemoryStoreVectorTests.java` (extend), or a new `storage/SqliteVectorIndexSlotsTests.java`

**Interfaces:**
- Consumes: `ModelSlotRegistry.runningEmbedding()`, `previousEmbeddingIfPromoted()` (Task 6).
- Produces: `SqliteVectorIndex(JdbcClient, VecCapability, ModelSlotRegistry, MemoryStore, PlatformTransactionManager)`.
  - The identity becomes `Hash.hash128(model, "\n", Integer.toString(dimension))`. No legacy identity is recognised: the first start after this change re-embeds once, through the existing `reconcileModel()` path.
  - If `previousEmbeddingIfPromoted() != null` and the existing `memories_vec` width differs, it drops and recreates `memories_vec` at the new width instead of failing. Otherwise `verifyDimensionOrFail()` runs as today, with its message naming "the embedding slot" instead of `pieria.model.embedding-dimension`.

- [ ] **Step 1: Write the failing tests:**
  - `embeddingProviderChangeWithSameModelKeepsVectors`
  - `acknowledgedWidthChangeRebuildsAtNewWidth`: the `memories_vec` DDL shows `FLOAT[768]` and every memory is queued.
  - `unexpectedWidthMismatchStillRefusesToStart`
- [ ] **Step 2: Run them and confirm they fail.**
- [ ] **Step 3: Implement it.**
- [ ] **Step 4: Run `./gradlew :daemon:test` and confirm it passes.**
- [ ] **Step 5: Commit:** `git commit -m "Key the vector index on embedding model and width, and rebuild on an approved change"`

---

### Task 8: REST API, status, privacy check and eval

**Files:**
- Create: `api/controller/ModelSlotsController.java`; shared DTOs `api/request/{ProviderRequest,SlotAssignmentRequest,SlotUpdateRequest,ModelTestRequest}.java`, `api/response/{ProviderResponse,SlotsResponse,SlotUpdateResponse,GeneratedBy}.java`
- Delete: `api/controller/ProviderTestController.java`, `shared/.../ProviderTestRequest.java` (`ProviderTestResponse.Tier` stays and is reused)
- Modify: `status/StatusService.java`, `shared/.../StatusResponse.java` (**remove** `modelProvider`, `extractionModel`, `synthesisModel`, `embeddingModel`, `providerLabel`, `providerType`; add `List<SlotsResponse.SlotView> slots`), `api/controller/StatusController.java`, every reader of the removed fields (`cli` status/doctor commands, `console/src/features/shell/Sidebar.tsx` and `GlobalConfigPage.tsx` — the console part may land in Task 13, but the CLI must compile here), bump `ApiVersion.CURRENT`
- Modify: `harvest/HarvestSourceService.java` (`usesRemoteModelProvider()` → `registry.anyRemote()`), `eval/.../LiveDaemon.java` (`modelMetadata()` from `ModelSlots.states()`), `eval/.../LiveModelGatewayFactory.java` and the eval CLI entry point (new `--models <file>` option), new `eval/.../EvalModels.java`
- Test: `api/ModelSlotsApiTests.java`, `status/StatusServiceTests.java` (extend), `harvest/HarvestSourceServiceTests.java` (extend)

**Interfaces:**
- Consumes: `ModelSlotRegistry`, `ModelSlots.states()`, `ProviderProbeService.probe`.
- Produces:
  - `ProviderRequest(String name, String dialect, String baseUrl, String apiKey, String apiVersion, Integer maxConcurrentCalls)`
  - `ProviderResponse(String id, String name, String dialect, String baseUrl, boolean hasApiKey, String apiVersion, int maxConcurrentCalls, List<String> usedBy)`
  - `SlotAssignmentRequest(String providerId, String model, String disabledEffort, String enabledEffort, Double inputPricePerMillion, Double outputPricePerMillion)`
  - `SlotUpdateRequest(SlotAssignmentRequest primary, SlotAssignmentRequest fallback, Boolean clearFallback, Boolean acknowledgeReembed)`
  - `SlotsResponse(List<SlotView> slots)`
    - `SlotView(String slot, AssignmentView primary, AssignmentView fallback, AssignmentView pendingPrimary, AssignmentView pendingFallback, String serving, Instant since, Instant cooldownUntil, String lastSwitchReason)`
    - `AssignmentView(String providerId, String providerName, String model, String disabledEffort, String enabledEffort, double inputPricePerMillion, double outputPricePerMillion, Integer embeddingDimension)`
  - `SlotUpdateResponse(SlotsResponse.SlotView slot, boolean restartRequired)`
  - `ModelTestRequest(String providerId, ProviderRequest draft, String slot, String model)`: exactly one of `providerId`/`draft`. A draft whose base URL differs from a saved provider of the same id must carry its own key (`api_key_required`, as today).
  - `GeneratedBy(String slot, String role, String provider, String model)`
  - `EvalModels` (eval module): `static EvalModels read(Path json)` and `void apply(ModelSlotRegistry registry)`. The file shape is `{"providers":[ProviderRequest…],"slots":{"small":{"primary":{"provider":"<name>","model":"…"},"fallback":{…}},…}}`, with providers referenced by name. `LiveDaemon`/`LiveModelGatewayFactory` apply it right after the context starts; without `--models` the seeded local default is used.
  - Endpoints:
    - `GET /v1/models/providers`, `POST /v1/models/providers` (201)
    - `PUT /v1/models/providers/{id}`, `DELETE /v1/models/providers/{id}` (204; 409 `{code:"provider_in_use", slots:[…]}`)
    - `GET /v1/models/providers/{id}/models` → `List<String>`
    - `GET /v1/models/slots`, `PUT /v1/models/slots/{slot}` → `SlotUpdateResponse`; `SlotValidationException` → 400 `{code:"invalid_slot", message}`
    - `POST /v1/models/test` → `ProviderTestResponse.Tier`

- [ ] **Step 1: Write the failing tests** (`@SpringBootTest` with the fake gateway setup the existing `*ApiTests` use):
  - `providerResponsesNeverContainTheKey`: POST with `apiKey:"sk-secret"`; GET and POST bodies don't contain `sk-secret`, and `hasApiKey` is true.
  - `deletingInUseProviderIs409WithSlots`
  - `invalidEmbeddingFallbackIs400`
  - `embeddingModelChangeReportsRestartRequired`
  - `slotsShowServingAndPending`
  - `statusCarriesSlotsAndNoUrls`: the status JSON has no `http`.
  - `harvestTreatsRemoteFallbackAsRemote`
  - `oldProviderTestEndpointIsGone`: POST `/v1/config/provider/test` → 404.
  - `EvalModelsTests` (eval module): `appliesProvidersAndSlotsByName`.
- [ ] **Step 2: Run them and confirm they fail.**
- [ ] **Step 3: Implement it.**
- [ ] **Step 4: Run `./gradlew :daemon:test :eval:test :shared:test` and confirm it passes.**
- [ ] **Step 5: Commit:** `git commit -m "Add the providers and slots API, slot status, and count fallbacks in the remote check"`

---

### Task 9: Provenance on memories, code summaries and recall answers

**Files:**
- Modify: `ingestion/MemoryPayloads.java` (add `withGeneratedBy`), `ingestion/IngestionService.java` (`storeMemory`), `code/CodeSummarizationService.java`, the code-index request DTO in shared (`CodeIndexRequest`: add `String use`), `api/controller/CodeController.java`, `retrieval/RetrievalService.java` (or wherever `synthesizeRecall` is invoked), shared `RecallResponse` (add `GeneratedBy answeredBy`)
- Test: `ingestion/MemoryPayloadsTests.java`, `ingestion/IngestionServiceTests.java` (extend), `code/CodeSummarizationServiceTests.java` (extend), the recall API test (extend)

**Interfaces:**
- Consumes: `InferenceUsageAccumulator.servedBy(Slot)`, `ModelRoleOverride.force`, `GeneratedBy`.
- Produces:
  - `MemoryPayloads.withGeneratedBy(String payload, Collection<ServedBy> servedBy): String` sets `"generated_by": [ {slot, role, provider, model}, … ]`. It leaves the payload unchanged when the collection is empty or the payload is not a JSON object (same policy as `withStatedAt`). Applied in `storeMemory` with `inferenceUsage.servedBy(Slot.SMALL)` of the running ingest.
  - Code summaries: the summary memory payload gets `generated_by` with `servedBy(Slot.BIG)`, captured by binding an accumulator around the `summarizeCode` call when none is bound. With `use` set, the content-hash skip is bypassed and the call runs inside `ModelRoleOverride.force(SlotRole.fromWire(use))`.
  - Recall: an accumulator is bound around synthesis, and `answeredBy` is its single BIG `ServedBy` (null when synthesis did not run).

- [ ] **Step 1: Write the failing tests:**
  - `generatedByIsAddedAsAList`
  - `nonObjectPayloadUnchanged`
  - `ingestStampsServingSmallModel`: a FakeModelGateway-backed ingest inside a bound accumulator that recorded a FALLBACK member stamps the stored memory's payload with `role:"fallback"`.
  - `forcedCodeSummaryBypassesHashAndUsesRole`
  - `recallResponseNamesTheAnsweringModel`
- [ ] **Step 2: Run them and confirm they fail.**
- [ ] **Step 3: Implement it.** `FakeModelGateway` may need to record a `ServedBy` into `InferenceUsageSink.current()` so ingestion tests see one; add that to the fake (test sources), never to production.
- [ ] **Step 4: Run `./gradlew :daemon:test` and confirm it passes.**
- [ ] **Step 5: Commit:** `git commit -m "Stamp memories, code summaries and recall answers with the model that made them"`

---

### Task 10: Wiki provenance, model-free fingerprints and regenerate with a chosen model

**Files:**
- Create: `modules/daemon/src/main/resources/db/migration/V18__generated_by.sql` (all provenance columns for Tasks 10–11)
- Modify: `wiki/WikiService.java` (`rendering`, `evaluate`), `wiki/WikiWorker.java`, `wiki/WikiRepository.java` + `storage/SqliteWikiStore.java` (`publish`, `enqueue`, version mapping), `wiki/WikiData.java` (`Version.generatedBy`, `Job.use`), shared `WikiEvaluateRequest` (add `String use`), shared `WikiResponse` (page/version/card `GeneratedBy generatedBy`), `api/controller/WikiController.java` (directory/search filter), 
- Test: `wiki/WikiServiceTests.java`, `wiki/WikiWorkerTests.java`, `storage/SqliteWikiStoreTests.java` (extend the existing ones)

**Interfaces:**
- Consumes: `ServedBy`, `ModelRoleOverride`, `InferenceUsageAccumulator.servedBy(Slot.BIG)`.
- Produces:
  - V18:
    - `wiki_versions` is rebuilt (create new, copy, drop, rename) with added `generated_role`, `generated_provider`, `generated_model`; the unique key becomes `UNIQUE(profile_id, page_id, fingerprint, generated_provider, generated_model)`
    - `wiki_jobs.use_role TEXT`
    - `cluster_syntheses` + `generated_role`, `generated_provider`, `generated_model`
    - `cluster_work_items.use_role TEXT`
    - `memory_assessments` + `generated_role`, `generated_provider` (the existing `model` column holds the served model)
  - Existing rows keep NULL `generated_*`; responses map that to `generatedBy: null`.
  - `WikiService.rendering(p)`: `Hash.hash128("wiki-prompt-2", String.valueOf(reasoning), inputTokens, outputTokens, maxSources)`, without the model. The prompt label is bumped so the change is explicit.
  - `WikiEvaluateRequest(Long expectedDescriptorRevision, String expectedVersionId, String intent, String use)`. With `use` set (`primary`|`fallback`), the "same fingerprint → ready" shortcut is skipped, the job is enqueued with `use_role`, and a `use:"fallback"` request on a slot with no fallback is 409 `{code:"no_fallback"}`.
  - `WikiRepository.enqueue(String p, Bundle bundle, int queueLimit, SlotRole use)`
  - `WikiRepository.publish(Job job, Bundle current, String body, ServedBy servedBy)`: the version id becomes `Hash.hash128(p, pageId, fingerprint, servedBy.providerName(), servedBy.model())`. The suppression guarantee is kept: if **any** suppressed version exists for (page, fingerprint), publish returns false.
  - `WikiWorker` binds `ModelRoleOverride.force(job.use())` when set, and passes `usage.servedBy(Slot.BIG)`'s single member to `publish`.
  - Filter by model: `GET /v1/profiles/{name}/wiki` and `/wiki/search` accept an optional `generatedModel` query parameter that keeps pages whose current version's `generated_model` equals it. Cards carry `generatedBy`.

- [ ] **Step 1: Write the failing tests:**
  - `modelChangeDoesNotStalePages`: publish under model A, change the BIG primary to B; the card freshness is `current`, the rendering-changed flag is false, and `evaluate(intent="refresh")` returns `ready`.
  - `regenerateWithFallbackCreatesSecondVersion`: the same evidence plus `use:"fallback"` enqueues a job; the worker publishes a new version whose `generatedBy.role=="fallback"`, and the page's current version is the new one.
  - `forcedFallbackFailureDoesNotUsePrimary`
  - `useFallbackWithoutFallbackIs409`
  - `suppressedFingerprintStaysSuppressedForAnyModel`
  - `pageResponseCarriesGeneratedBy`
  - `directoryFiltersByGeneratedModel`
  - `midJobSwitchStampsServingMember`: the primary fails transiently mid-job; the version is stamped `fallback` and the job does not fail as `inputs_changed`.
- [ ] **Step 2: Run them and confirm they fail.**
- [ ] **Step 3: Implement it.**
- [ ] **Step 4: Run `./gradlew :daemon:test` and confirm it passes.**
- [ ] **Step 5: Commit:** `git commit -m "Record which model wrote each wiki page and let a page be regenerated with a chosen model"`

---

### Task 11: Cluster and assessment provenance with a chosen model

**Files:**
- Modify: `cluster/ClusterGenerationService.java`, `cluster/ClusterRepository.java`, `cluster/SqliteClusterStore.java` (`publish`, `enqueueRegeneration`, synthesis mapping), `api/controller/ClusterController.java` (regenerate body), `importance/AssessmentWorker.java`, `importance/AssessmentService.java` (`reassess`), `storage/SqliteImportanceStore.java`, `api/controller/AssessmentController.java`, the matching shared response DTOs (add `GeneratedBy generatedBy`)
- Test: extend `cluster/ClusterGenerationServiceTests.java`, `api/ClusterApiTests.java` (or the existing cluster controller test), `importance/AssessmentWorkerTests.java`, `api/AssessmentApiTests.java`

**Interfaces:**
- Consumes: V18 columns (Task 10), `ModelRoleOverride`, `InferenceUsageAccumulator.servedBy`.
- Produces:
  - `ClusterRepository.publish(..., String modelVersion, String promptVersion, String validation, String actor, List<float[]> claimEmbeddings, ServedBy servedBy)`, with one parameter appended to both overloads.
  - `ClusterRepository.enqueueRegeneration(String runId, String clusterId, long expectedRevision, SlotRole use)`. `ClusterController.regenerate` takes `record Regenerate(long expectedRevision, String use)`.
  - `ClusterGenerationService` binds `ModelRoleOverride.force(use)` while processing a work item with `use_role`, and stamps `servedBy(Slot.BIG)`.
  - `AssessmentService.reassess(String profileName, SlotRole use)`: the role travels with the reassess task, and `AssessmentWorker` binds it. The saved `Assessment` carries the served SMALL member (`model`, `generated_role`, `generated_provider`).
  - `POST /v1/profiles/{name}/assessment/reassess` accepts an optional body `{ "use": "primary"|"fallback" }`.
  - Filter by model: the cluster list endpoint (`ClusterController`'s list `GET`) accepts an optional `generatedModel` query parameter that matches the current synthesis's `generated_model`.

- [ ] **Step 1: Write the failing tests:**
  - `clusterSynthesisStampsServingModel`
  - `regenerateWithFallbackUsesFallbackOnly`
  - `assessmentStoresServedModelAndRole`
  - `reassessWithFallbackBindsRole`
  - `clusterListFiltersByGeneratedModel`
- [ ] **Step 2: Run them and confirm they fail.**
- [ ] **Step 3: Implement it.**
- [ ] **Step 4: Run `./gradlew :daemon:test` and confirm it passes.**
- [ ] **Step 5: Commit:** `git commit -m "Stamp cluster summaries and assessments with their model and allow a chosen model on regenerate"`

---

### Task 12: `pieria models` CLI

**Files:**
- Create: `modules/shared/src/main/java/dev/alvo/pieria/client/ModelsClient.java`
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/command/models/{ModelsCommand,ModelsListCommand,ProviderAddCommand,ProviderUpdateCommand,ProviderRemoveCommand,SlotSetCommand,SlotClearFallbackCommand,ModelsTestCommand}.java`
- Modify: `cli/PieriaCli.java` (register `ModelsCommand`)
- Test: `modules/cli/src/test/java/dev/alvo/pieria/cli/command/models/ModelsCommandTests.java`

**Interfaces:**
- Consumes: Task 8 endpoints and DTOs.
- Produces:
  - `ModelsClient(String baseUrl)` / `(String baseUrl, ClientIdentity)` in the style of `SleepClient`, with:
    - `List<ProviderResponse> providers()`
    - `ProviderResponse addProvider(ProviderRequest)`
    - `ProviderResponse updateProvider(String id, ProviderRequest)`
    - `void removeProvider(String id)`
    - `SlotsResponse slots()`
    - `SlotUpdateResponse setSlot(String slot, SlotUpdateRequest)`
    - `ProviderTestResponse.Tier test(ModelTestRequest)`
  - Commands:
    - `pieria models list`: providers table, then slots with the serving marker.
    - `pieria models provider add --name --dialect --base-url [--api-key-stdin] [--api-version] [--max-concurrent]`. The key is read from stdin, never from an argument, so it stays out of shell history.
    - `pieria models provider update <name> …` and `pieria models provider remove <name>`
    - `pieria models slot set <small|big|embedding> --primary <provider>/<model> [--fallback <provider>/<model>] [--disabled-effort] [--enabled-effort] [--input-price] [--output-price] [--acknowledge-reembed]`
    - `pieria models slot clear-fallback <slot>`
    - `pieria models test <provider> <slot> <model>`
  - Provider references are by **name** on the command line and resolved to the id through `providers()`.

- [ ] **Step 1: Write the failing tests** against a throwaway localhost HTTP stub, as AGENTS.md prescribes:
  - `listPrintsServingMarker`
  - `addReadsKeyFromStdinAndNeverEchoesIt`
  - `slotSetParsesProviderSlashModel`: the model may contain `:` and `/` after the first `/`, e.g. `local/qwen3.5:9b-mlx` and `openrouter/meta/llama-3`.
  - `embeddingChangeWithoutAcknowledgeShowsServerMessage`
  - `removeInUseShowsSlots`
- [ ] **Step 2: Run `./gradlew :cli:test --tests '*ModelsCommandTests'` and confirm it fails.**
- [ ] **Step 3: Implement it.**
- [ ] **Step 4: Run `./gradlew :cli:test :shared:test` and confirm it passes.**
- [ ] **Step 5: Commit:** `git commit -m "Add pieria models to manage providers and slots from the terminal"`

---

### Task 13: Console: Models page and provenance labels

**Files:**
- Create: `console/src/api/models.ts`, `console/src/features/models/{ModelsPage.tsx,ModelsPage.test.tsx,models.module.css}`
- Modify: `console/src/routes.tsx`, `console/src/features/shell/Sidebar.tsx` (nav entry; the provider label comes from status as today), `console/src/features/config/GlobalConfigPage.tsx` (remove the "Model provider" card and the `pieria.provider.*` key map; link to the Models page), `console/src/api/config.ts` (remove `testProvider`), `console/src/api/types.ts`, `console/src/api/wiki.ts` + `console/src/features/wiki/WikiPage.tsx` (show `generatedBy`; "Regenerate with… primary / fallback"; a "Written by" model filter on the directory), `console/src/api/clusters.ts` and the cluster view (same, with the same filter), `console/src/api/recall.ts` + the recall view (show `answeredBy`)
- Test: `ModelsPage.test.tsx`, extend `GlobalConfigPage.test.tsx` and the wiki page test if present

**Interfaces:**
- Consumes: Task 8 endpoints; `generatedBy` and `answeredBy` from Tasks 9–11; `use` on wiki evaluate and cluster regenerate.
- Produces: `models.ts` exports:
  - `listProviders()`, `createProvider(body)`, `updateProvider(id, body)`, `deleteProvider(id)`
  - `listProviderModels(id)`, `getSlots()`, `setSlot(slot, body)`, `testModel(body)`
  - The types mirror Task 8's DTOs.

Layout follows the spec's sketch: a providers list (name, dialect, URL, key ●/—, limit, edit, test) and three slot cards (primary, fallback, serving badge "on fallback since … · back to primary at …"). Model pickers offer `listProviderModels` with free text allowed. An embedding model change opens a confirm dialog with the copy "Changing the embedding model re-embeds every memory after the next restart." and sends `acknowledgeReembed: true`.

- [ ] **Step 1: Write the failing tests** (Vitest + the existing `test/render.tsx` helper):
  - `showsProvidersWithoutKeys`: the rendered DOM never contains the mocked key value.
  - `slotCardShowsFallbackBadge`
  - `embeddingChangeAsksToAcknowledge`
  - `deleteInUseShowsSlots`
  - `globalConfigHasNoProviderCard`
  - `wikiPageShowsGeneratedByAndRegenerateWithFallback`: clicking it sends `use:"fallback"`.
- [ ] **Step 2: Run `cd console && npm test` and confirm it fails.**
- [ ] **Step 3: Implement it.**
- [ ] **Step 4: Run `cd console && npm run typecheck && npm test` and confirm it passes.**
- [ ] **Step 5: Commit:** `git commit -m "Console: manage providers and slots, and show which model wrote each page"`

---

### Task 14: Documentation

**Files:**
- Modify: `AGENTS.md` (Architecture → Core abstractions: `ModelGateway` now routes through slots; add a Key design constraint "**Models are slots with a fallback, and every stored result names its model**" covering: three slots, primary + one fallback, transient-only switch after retries, cooldown, embedding fallback must match model and width, the serving guard, the model left out of wiki fingerprints, `generated_by`, API keys write-only and stored in the database. Add the `/v1/models/*` rows to the REST table.)
- Modify: `docs/SPEC.md` (configuration section), `modules/daemon/README.md`, `modules/eval/README.md` (the `--models` file), `console` docs in `docs/WEB_CONSOLE_REBUILD.md` (Models page endpoints)
- Create: `docs/phases/phase-21-model-slots.md`, in the style of `phase-20-drop-in-documents.md`: what changed, why, and the decisions (fallback first-class, provenance, pending embedding changes, no backward compatibility)

- [ ] **Step 1: Write the docs.**
- [ ] **Step 2: Run `grep -rn "pieria.provider\." docs AGENTS.md modules/*/README.md`.** Only historical phase docs and specs/plans may mention the old keys; user-facing docs must not.
- [ ] **Step 3: Run `./gradlew test` and confirm the full suite passes.**
- [ ] **Step 4: Commit:** `git commit -m "Document model slots, fallback and provenance"`

---

### Task 15: Remove existing compatibility layers

Pieria has no users, so code that exists only to keep old Pieria config, data, URLs or payloads working is deleted, not maintained.

**Files (confirmed candidates; verify each before deleting):**
- Delete: `config/LegacyReminiscenceKeysPostProcessor.java`, its test, its `META-INF/spring.factories` entry, its `DaemonNativeHints` entry if any, and its docs mentions (`pieria.reminiscence.*`)
- Modify: `api/controller/ConsoleController.java`: delete `legacyRoot` (the `/` and `/index.html` redirect carrying old `?view=` links). `GET /` then answers 404 like any unknown path, unless another handler owns it; confirm with a test.
- Modify: `console/src/routes.tsx`, `console/src/lib/routes.ts`: delete the legacy `?view=&profile=&page=&cluster=` mapping. This does **not** cover the current in-app `graph?view=clusters` route, which is a live feature and stays.
- Modify: `storage/SqliteWikiStore.java` `syncClusters`: the comment says "Existing topic pages retain their URLs as legacy entries". Read the code; if it keeps or creates `wiki_redirects`/topic entries only for old URLs, remove that branch. If it is live behaviour (current redirects the console follows), leave it and say so in the commit message.
- Modify: `modules/shared/.../DaemonOverrides.java`: delete the three convenience constructors that exist for old call sites, and update callers (`ProfileConfigService`, `PieriaConfigFile`, tests) to the canonical constructor. Add a `static DaemonOverrides empty()` if that reads better at the many `(null, null)` sites.
- Sweep: `rg -n -i 'legacy|deprecated|backward|compat' modules console/src -g '!**/build/**'` and delete any remaining layer of the same kind found in production code.

**Keep (these are not Pieria compatibility layers):** `DocumentReaders.LEGACY_OFFICE_MESSAGE` (it tells users old Office formats are unsupported), `HookInput`/`CcPostToolUseCommand` tolerance of older *Claude Code* hook payloads (an external harness we do not control), and `AzureUrlPathMode.LEGACY` (the Azure SDK's own name for its URL style).

- [ ] **Step 1: Write the failing tests.** `rootPathIsNotRedirected` (`GET /` is not 302 to `/console/`) and `reminiscenceKeysAreIgnored` (a property `pieria.reminiscence.budget=5` leaves `pieria.sleep.budget` at its default). Delete the tests that asserted the removed behaviour.
- [ ] **Step 2: Run `./gradlew :daemon:test --tests '*ConsoleController*' --tests '*Sleep*Properties*'` and confirm the new tests fail.**
- [ ] **Step 3: Delete the layers listed above.**
- [ ] **Step 4: Run `./gradlew test` and `cd console && npm run typecheck && npm test`, and confirm both pass.**
- [ ] **Step 5: Commit:** `git commit -m "Remove compatibility layers for old config keys, console URLs and call sites"`
