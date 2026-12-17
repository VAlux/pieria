# CLI-managed Docker stack Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make `pieria setup` take a machine with Docker to a running, healthy Pieria, and make `pieria start | stop | restart | logs | status | update` control that stack.

**Architecture:** Each CLI build embeds the repository's `compose.yaml` with the image tag pinned at build time. A new package `dev.alvo.pieria.cli.modules.stack` writes it into `<PIERIA_HOME>/compose/`, drives `docker compose` as a subprocess there under project name `pieria`, and waits for `/pieria-health` through the console's published port. Commands are thin picocli wrappers over that package.

**Tech Stack:** Java 25, picocli 4.7.6, Jackson tree model (from `:shared`), Gradle Kotlin DSL, GraalVM native image, JUnit 5 + AssertJ.

**Spec:** `docs/superpowers/specs/2026-12-16-cli-managed-docker-design.md`

## Global Constraints

- Every Compose call is `docker compose --project-directory <PIERIA_HOME>/compose --project-name pieria <args>`.
- The CLI never runs `down -v`, `volume rm`, or anything else that removes the `data` volume.
- The CLI never edits `compose.override.yaml` or `.env`; the only write is the adoption copy, and only when the target file is absent.
- Floors: Docker Engine **28**, Docker Compose **2.21.0** (first version whose `ps --format json` emits one object per line; parse arrays too).
- Model providers are never checked. Health means `GET /pieria-health` returns 2xx (`HealthClient.awaitHealthy`), which the daemon answers from the DB check alone.
- Health wait default: **120 seconds**, option `--timeout <seconds>`.
- Default registry prefix `ghcr.io/valux`; images `<prefix>/pieria-daemon:<tag>` and `<prefix>/pieria-console:<tag>`.
- Native image: parse Docker JSON with `JsonNode` only (no reflection-bound DTOs); every new classpath resource is listed in `modules/cli/src/main/resources/META-INF/native-image/dev.alvo.pieria/cli/resource-config.json`.
- No production test seams (AGENTS.md). Command tests run against a fake `docker` first on the test JVM's `PATH` and a `StubDaemon`; per-test install roots come from a temporary `user.home`.
- No new dependencies. Test classes end in `Tests`. Run `./gradlew :cli:test` per task and `./gradlew test` before the last commit. Never run `nativeCompile`, `cliDist` or `deployLocal`.
- Commit subjects follow the repository's style: a plain sentence, no prefix.

## Review Focus

1. **No model provider reachable** — the daemon answers health 200 with `modelProvider` down; setup must succeed and say nothing about Ollama. Test: Task 5 `setupSucceedsWhenTheModelProviderIsDown`.
2. **Docker installed but stopped, or socket permission denied** — a one-paragraph fix, never a stack trace. Tests: Task 4 `engineNotRunning…`, `permissionDenied…`.
3. **Pull denied or offline** (private GHCR package, no network) — `up` fails; the CLI stops before the health wait and says the images could not be pulled or started. Test: Task 5 `composeFailureStopsBeforeTheHealthWait`.
4. **Console port changed in `compose.override.yaml`** — health must follow `docker compose port console 8080`, not assume 8077. Tests: Task 3 `consoleUrlFollowsThePublishedPort`, Task 5 uses a stub on a random port.
5. **`docker compose ps` output shapes** — one object per line, a JSON array, or empty output when no containers exist. Test: Task 3 `containersParsesLinesArraysAndEmptyOutput`.

---

### Task 1: Embed the pinned Compose file

**Files:**
- Modify: `modules/cli/build.gradle.kts` (add `stageCompose` next to `stageVersion`)
- Modify: `modules/cli/src/main/resources/META-INF/native-image/dev.alvo.pieria/cli/resource-config.json`
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/ManagedSettings.java`
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/ComposeTemplate.java`
- Test: `modules/cli/src/test/java/dev/alvo/pieria/cli/modules/stack/ComposeTemplateTests.java`, `ManagedSettingsTests.java`

**Interfaces:**
- Produces:
  - `record ManagedSettings(String registry, String imageTag)` — `null` means default. `static final String DEFAULT_REGISTRY = "ghcr.io/valux"`; `static ManagedSettings defaults()`; `static ManagedSettings read(Path file) throws IOException` (missing file → defaults); `void write(Path file) throws IOException` (properties keys `registry`, `image-tag`, omitted when null); `ManagedSettings withRegistry(String)`, `withImageTag(String)` (blank → null); `String effectiveRegistry()`.
  - `final class ComposeTemplate` — `static ComposeTemplate embedded()` (reads classpath `/compose/compose.yaml`, `IllegalStateException` if absent); `String pinnedTag()`; `String render(ManagedSettings settings)`; `static final String HEADER`.

- [ ] **Step 1: Add the Gradle staging task**

`stageCompose` (a `Copy`/`Sync` into `build/generated/compose-resources`, registered with `sourceSets["main"].resources.srcDir`) copies the root `compose.yaml` to `compose/compose.yaml`, replacing `${PIERIA_VERSION:-dev}` with `providers.gradleProperty("pieriaVersion")` when present and non-blank, else `dev`. Declare the property as a task input. Add `{"pattern": "compose/.*"}` to `resource-config.json`.

- [ ] **Step 2: Write the failing tests**

```java
@Test void embeddedFileIsPinnedToDevInTestBuilds() {
  ComposeTemplate t = ComposeTemplate.embedded();
  assertThat(t.pinnedTag()).isEqualTo("dev");
}
@Test void renderPrependsTheHeaderAndKeepsTheDefaults() {
  String out = ComposeTemplate.embedded().render(ManagedSettings.defaults());
  assertThat(out).startsWith(ComposeTemplate.HEADER)
    .contains("image: ghcr.io/valux/pieria-daemon:dev")
    .contains("image: ghcr.io/valux/pieria-console:dev")
    .contains("name: pieria").doesNotContain("${PIERIA_VERSION");
}
@Test void renderAppliesRegistryAndTagOverrides() {
  String out = ComposeTemplate.embedded().render(new ManagedSettings("mirror.example/team", "v9.9.9.9"));
  assertThat(out).contains("image: mirror.example/team/pieria-daemon:v9.9.9.9")
    .contains("image: mirror.example/team/pieria-console:v9.9.9.9").doesNotContain("ghcr.io/valux");
}
// ManagedSettingsTests: round-trip through write/read; missing file reads as defaults();
// withImageTag("") clears the tag; effectiveRegistry() of defaults is "ghcr.io/valux".
```

- [ ] **Step 3: Run and see them fail**

Run: `./gradlew :cli:test --tests '*ComposeTemplateTests' --tests '*ManagedSettingsTests'`
Expected: compilation failure (classes do not exist).

- [ ] **Step 4: Implement `ManagedSettings` and `ComposeTemplate`**

`pinnedTag()` reads the tag from the `pieria-daemon:` image line. `render` replaces `ghcr.io/valux/pieria-` with `<registry>/pieria-` and, when `imageTag` is set, the pinned tag on both image lines. `HEADER` is exactly:

```
# Managed by the pieria CLI and pinned to its release. `pieria setup`, `pieria start` and
# `pieria update` overwrite this file. Put your changes in compose.override.yaml.
```

- [ ] **Step 5: Run the tests and see them pass**

Run: `./gradlew :cli:test --tests '*ComposeTemplateTests' --tests '*ManagedSettingsTests'` — Expected: PASS.

- [ ] **Step 6: Commit**

`git commit -m "Embed the release-pinned Compose file in the CLI"`

---

### Task 2: Find and run `docker`, with a fake for tests

**Files:**
- Modify: `modules/cli/build.gradle.kts` (`tasks.test` environment)
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/DockerLocator.java`
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/DockerCli.java`
- Create: `modules/cli/src/test/java/dev/alvo/pieria/cli/testsupport/FakeDocker.java`
- Test: `modules/cli/src/test/java/dev/alvo/pieria/cli/modules/stack/DockerLocatorTests.java`, `DockerCliTests.java`

**Interfaces:**
- Consumes: `CommandRunner.Result` (`dev.alvo.pieria.cli.modules.update`).
- Produces:
  - `DockerLocator.find(String pathValue, boolean windows) -> Optional<Path>` — first `docker` (`docker.exe` when `windows`) that is a regular, executable file on the `PATH` value.
  - `DockerCli(Path executable)`; `static Optional<DockerCli> locate()` (uses `System.getenv("PATH")` and `OsFamily`); `CommandRunner.Result capture(List<String> args)` (combined output, 60 s budget); `int stream(List<String> args)` (inherits stdio, no timeout, returns exit code).
  - Test support `FakeDocker`: `static FakeDocker reset()`; `FakeDocker on(String argsGlob, int exitCode, String stdout)` (first registered match wins; unmatched calls exit 0 with no output); `List<String> calls()` (one entry per call, arguments joined by single spaces).

- [ ] **Step 1: Configure the test JVM**

In `tasks.test`: `FAKE_DOCKER_DIR=<build>/fake-docker`, `PATH=<build>/fake-docker/bin` + path separator + the inherited `PATH`, and `PIERIA_HOME=""` (blank is treated as unset, so the install root comes from `user.home`).

- [ ] **Step 2: Write `FakeDocker`**

`reset()` (re)writes `bin/docker` as executable, empties `rules/` and `calls.log`. Each `on(...)` writes `rules/<n>` as three parts: glob, exit code, stdout. The script:

```bash
#!/usr/bin/env bash
dir="$FAKE_DOCKER_DIR"
printf '%s\n' "$*" >> "$dir/calls.log"
for rule in $(ls "$dir/rules" 2>/dev/null | sort -n); do
  pattern="$(sed -n 1p "$dir/rules/$rule")"
  if [[ "$*" == $pattern ]]; then
    sed -n '3,$p' "$dir/rules/$rule"
    exit "$(sed -n 2p "$dir/rules/$rule")"
  fi
done
exit 0
```

- [ ] **Step 3: Write the failing tests**

```java
// DockerLocatorTests (temp dirs, no fake needed)
@Test void findsTheFirstExecutableDockerOnThePath()     // two dirs, both with docker → first wins
@Test void skipsNonExecutableAndMissingEntries()        // non-executable file and a missing dir are skipped
@Test void looksForDockerExeOnWindows()                 // windows=true finds docker.exe, ignores docker
@Test void emptyPathFindsNothing()                      // "" and null → Optional.empty()
// DockerCliTests
@Test void captureReturnsExitCodeAndOutput() {
  FakeDocker fake = FakeDocker.reset().on("version*", 0, "28.1.1");
  CommandRunner.Result r = DockerCli.locate().orElseThrow().capture(List.of("version", "--format", "x"));
  assertThat(r.exitCode()).isZero();
  assertThat(r.output().strip()).isEqualTo("28.1.1");
  assertThat(fake.calls()).containsExactly("version --format x");
}
@Test void streamReturnsTheExitCode()                   // rule exit 3 → stream(...) == 3
```

- [ ] **Step 4: Run and see them fail** — `./gradlew :cli:test --tests '*DockerLocatorTests' --tests '*DockerCliTests'`; Expected: compilation failure.

- [ ] **Step 5: Implement `DockerLocator` and `DockerCli`** — `ProcessBuilder`; `capture` merges stderr into stdout; `stream` uses `inheritIO()`.

- [ ] **Step 6: Run the tests and see them pass** (same command) — Expected: PASS. Then `./gradlew :cli:test` to confirm the blank `PIERIA_HOME` and changed `PATH` break no existing test.

- [ ] **Step 7: Commit** — `git commit -m "Locate and run the docker command from the CLI"`

---

### Task 3: The Compose project and release versions

**Files:**
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/ComposeProject.java`
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/ContainerState.java`
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/ExistingProject.java`
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/StackVersions.java`
- Test: `ComposeProjectTests.java`, `StackVersionsTests.java` in the same test package

**Interfaces:**
- Consumes: `DockerCli` (Task 2).
- Produces:
  - `ComposeProject(DockerCli docker, Path directory)`; `static final String NAME = "pieria"`; `int up()` → `up -d --pull missing` (streamed); `int stop()`; `int restart(String service)`; `int logs(boolean follow, int tail, String service)`; `CommandRunner.Result recentLogs(int tail)` → `logs --no-color --tail <n> daemon` (captured); `CommandRunner.Result psTable()` → `ps --all` (captured); `List<ContainerState> containers()` → `ps --all --format json`; `Optional<String> consoleUrl()` → `port console 8080`; `static Optional<ExistingProject> find(DockerCli docker)` → `compose ls --all --format json`, entry named `pieria`.
  - `record ContainerState(String service, String state, String health, String image)` with `String tag()` (text after the last `:` of the image, or `""`).
  - `record ExistingProject(String status, List<Path> configFiles)` with `Path directory()` (parent of the first config file), `boolean running()` (`status` starts with `running`), `boolean managedBy(Path dir)`.
  - `StackVersions.compare(String a, String b) -> int` for release tags `v<digits>(.<digits>)*`; `StackVersions.isRelease(String tag)`; `StackVersions.newerThan(String pinned, List<String> runningTags) -> Optional<String>` (highest running release tag above `pinned`; empty when `pinned` is not a release).

- [ ] **Step 1: Write the failing tests**

```java
@Test void everyCallNamesTheManagedDirectoryAndProject() {
  FakeDocker fake = FakeDocker.reset();
  new ComposeProject(DockerCli.locate().orElseThrow(), dir).stop();
  assertThat(fake.calls()).containsExactly("compose --project-directory " + dir + " --project-name pieria stop");
}
@Test void upPullsOnlyMissingImages()            // call ends with "up -d --pull missing"
@Test void containersParsesLinesArraysAndEmptyOutput() {
  // NDJSON: two lines {"Service":"daemon","State":"running","Health":"healthy","Image":"ghcr.io/valux/pieria-daemon:v0.3.0.0"} …
  // JSON array with the same two objects → same result; "" → empty list
  assertThat(containers).extracting(ContainerState::service, ContainerState::tag)
    .containsExactly(tuple("daemon", "v0.3.0.0"), tuple("console", "v0.3.0.0"));
}
@Test void consoleUrlFollowsThePublishedPort() {
  // "127.0.0.1:18077" → "http://127.0.0.1:18077"; "0.0.0.0:8077" and "[::]:8077" → "http://127.0.0.1:8077";
  // "[::1]:8077" → "http://[::1]:8077"; exit code 1 → Optional.empty()
}
@Test void findReadsTheComposeLsEntryNamedPieria() {
  // [{"Name":"other",...},{"Name":"pieria","Status":"running(2)","ConfigFiles":"/srv/pieria/compose.yaml,/srv/pieria/compose.override.yaml"}]
  assertThat(found.directory()).isEqualTo(Path.of("/srv/pieria"));
  assertThat(found.running()).isTrue();
  assertThat(found.managedBy(Path.of("/srv/pieria"))).isTrue();
}
@Test void findIsEmptyWithoutAPieriaProjectOrWhenLsFails()
// StackVersionsTests
@Test void comparesReleaseTagsNumerically()      // v0.10.0.0 > v0.9.9.9; v1.0 == v1.0
@Test void newerThanFindsANewerRunningRelease()  // pinned v0.2.0.2, running [v0.3.0.0] → v0.3.0.0
@Test void newerThanIgnoresDevAndUnknownTags()   // pinned "dev" → empty; running ["dev","latest"] → empty
```

- [ ] **Step 2: Run and see them fail** — `./gradlew :cli:test --tests '*ComposeProjectTests' --tests '*StackVersionsTests'`; Expected: compilation failure.

- [ ] **Step 3: Implement** — JSON via a Jackson `ObjectMapper` and `readTree` only (no bound types). For `consoleUrl`, use the last non-blank output line.

- [ ] **Step 4: Run the tests and see them pass** (same command) — Expected: PASS.

- [ ] **Step 5: Commit** — `git commit -m "Drive the pieria Compose project and compare release tags"`

---

### Task 4: Preflight checks

**Files:**
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/Preflight.java`
- Test: `modules/cli/src/test/java/dev/alvo/pieria/cli/modules/stack/PreflightTests.java`

**Interfaces:**
- Consumes: `DockerCli`, `ComposeProject.find` (Tasks 2–3).
- Produces: `Preflight(Optional<DockerCli> docker, OsFamily os, int port)`; `static final int CONSOLE_PORT = 8077`; `Report run()` (stops at the first failure); `record Check(String name, boolean ok, String detail)`; `record Report(List<Check> checks)` with `boolean ok()` and `Optional<Check> failure()`.

Checks, in order, named exactly `Docker command`, `Docker engine`, `Engine version`, `Docker Compose`, `Port <port>`:
1. `docker` present.
2. `docker version --format {{.Server.Version}}` exits 0. Output containing `permission denied` → permission message; otherwise → not-running message.
3. The major version is at least 28.
4. `docker compose version --short` exits 0 and the version (leading `v` stripped) is at least 2.21.0.
5. Binding a `ServerSocket` on `127.0.0.1:<port>` succeeds, or `ComposeProject.find` reports a running `pieria` project.

Messages (`detail` of a failed check), exactly:
- missing, macOS: ``Pieria runs in Docker, and the `docker` command was not found. Install Docker Desktop (https://docs.docker.com/desktop/), or OrbStack or Colima, then run `pieria setup` again.``
- missing, Linux: ``Pieria runs in Docker, and the `docker` command was not found. Install Docker Engine (https://docs.docker.com/engine/install/), then run `pieria setup` again.``
- missing, Windows: ``Pieria runs in Docker, and the `docker` command was not found. Install Docker Desktop (https://docs.docker.com/desktop/), then run `pieria setup` again.``
- permission: ``Docker is installed, but this user may not use it. Add yourself to the docker group (sudo usermod -aG docker $USER), log in again, then run `pieria setup` again.``
- not running: ``Docker is installed but not running. Start Docker Desktop or the Docker service, then run `pieria setup` again.``
- engine: ``Docker Engine <v> is too old. Pieria needs 28 or newer for loopback-only port publishing.``
- compose: ``Pieria needs Docker Compose 2.21.0 or newer, found <v or "none">. Update Docker Desktop, or install the docker-compose-plugin package.``
- port: ``Something other than Pieria's containers is listening on 127.0.0.1:<port>. If it is an older native Pieria daemon, see https://github.com/VAlux/pieria/blob/main/docs/DOCKER.md#move-an-existing-native-installation. Otherwise stop it and run `pieria setup` again.``

- [ ] **Step 1: Write the failing tests** (fake Docker; a free ephemeral port unless stated)

```java
@Test void allChecksPassOnAHealthyEngine()                 // version 28.1.1, compose v2.29.1 → ok(), 5 checks
@Test void missingDockerNamesTheInstallForEachPlatform()   // Optional.empty() × OsFamily.MAC/LINUX/WINDOWS → exact messages
@Test void engineNotRunningSaysToStartDocker()             // version exits 1 "Cannot connect to the Docker daemon" → not-running message
@Test void permissionDeniedSaysToJoinTheDockerGroup()      // exits 1 "...permission denied..." → permission message
@Test void oldEngineIsRefused()                            // "27.5.0" → engine message, Docker Compose not called
@Test void oldOrMissingComposeIsRefused()                  // "2.20.3" and exit 1 → compose message
@Test void busyPortFailsUnlessPieriaIsRunningThere()       // occupy a ServerSocket; ls without pieria → port message;
                                                           // ls with running pieria → ok()
```

- [ ] **Step 2: Run and see them fail** — `./gradlew :cli:test --tests '*PreflightTests'`; Expected: compilation failure.

- [ ] **Step 3: Implement `Preflight`.**

- [ ] **Step 4: Run the tests and see them pass** (same command) — Expected: PASS.

- [ ] **Step 5: Commit** — `git commit -m "Check Docker, Compose and the console port before starting Pieria"`

---

### Task 5: `pieria setup`

**Files:**
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/ManagedStack.java`
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/modules/stack/StackLauncher.java`
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/command/daemon/SetupCommand.java`
- Modify: `modules/cli/src/main/java/dev/alvo/pieria/cli/PieriaCli.java` (register `SetupCommand` before `DaemonStatusCommand`)
- Test: `ManagedStackTests.java` (stack package), `modules/cli/src/test/java/dev/alvo/pieria/cli/command/daemon/SetupCommandTests.java`

**Interfaces:**
- Consumes: Tasks 1–4; `HealthClient(String).awaitHealthy(Duration)`; `InstallHome.forExecutable`.
- Produces:
  - `ManagedStack(Path directory)`; `static ManagedStack locate()` → `InstallHome.forExecutable("pieria", System::getenv, Path.of(System.getProperty("user.home")), windows).resolve("compose")`; `Path directory()`; `boolean isSetUp()` (`compose.yaml` exists); `ManagedSettings settings()`; `void write(ComposeTemplate template, ManagedSettings settings)` (creates the directory, writes `compose.yaml` and `managed.properties`); `List<String> adoptFrom(Path oldDirectory)` (copies `compose.override.yaml` and `.env` only when absent here; returns the names copied).
  - `StackLauncher(DockerCli docker, ManagedStack stack, ComposeTemplate template, Logger log)`; `int launch(ManagedSettings settings, Duration timeout, boolean force)` runs the downgrade guard (`StackVersions.newerThan(template-tag-after-overrides, containers' tags)`, refused unless `force`), then `write`, `up()`, the health wait at `consoleUrl()`, and returns 0 or 1. `int awaitHealthy(Duration timeout)` (wait plus failure evidence) is public for `restart`.
  - `SetupCommand` options: `--check`, `--yes`, `--force`, `--registry <prefix>`, hidden `--image-tag <tag>`, `--timeout <seconds>` (default 120). Exit codes: 0 success, 1 any failure.

Flow of `setup` (spec § `pieria setup`): preflight (`--check` prints every check as `✓ name` / `✗ name: detail` and stops); `ComposeProject.find`, and if the project is not managed by this directory, adoption. Adoption needs `--yes` or an interactive console (`System.console() != null`) answered `y`; otherwise it stops with ``A pieria Compose project already runs from <dir>. Run `pieria setup --yes` to let this CLI manage it.`` Next it merges `--registry` and `--image-tag` into the stored settings and calls `launch`. On success it prints:

```
Pieria is running: <consoleUrl>/console/
Next:
  Configure a model provider in the console's Models page, or with `pieria models`.
  Connect a coding tool: pieria harness install claude-code   (or codex, opencode)
```

Before the health wait it prints `Waiting for Pieria to become healthy (up to <n> seconds)…`; Compose's own pull and start progress is streamed.

Failure messages: after a non-zero `up`: ``Docker Compose could not pull or start Pieria's images (exit <n>). Check the output above, your network, and access to <registry>.`` On health timeout: ``Pieria did not become healthy within <n> seconds.``, then the `psTable()` output and `recentLogs(40)` output. On the guard: ``The containers run <running>, newer than this CLI (<pinned>). Update the CLI with `pieria update --version <running>`, or pass --force.``

Command tests set `user.home` to a `@TempDir` (restored after each test), use `FakeDocker` rules for `version`, `compose version`, `compose ls`, `compose * ps *`, `compose * port console 8080` (answering `127.0.0.1:<stub port>`), and a `StubDaemon` for health. A fresh-setup test that needs port 8077 free calls `assumeTrue` on it, since developer machines often run Pieria there.

- [ ] **Step 1: Write the failing tests**

```java
// ManagedStackTests
@Test void writeCreatesTheDirectoryWithFileAndSettings()
@Test void adoptCopiesOnlyMissingUserFiles()   // old has .env + override; here has .env → returns ["compose.override.yaml"], .env unchanged
@Test void locateUsesTheInstallRootUnderUserHome() // user.home=tmp → tmp/.local/share/pieria/compose (non-Windows)
// SetupCommandTests
@Test void freshSetupWritesTheFileStartsAndWaitsForHealth() {
  // compose.yaml exists with HEADER; calls contain "... up -d --pull missing" then "... port console 8080";
  // stdout contains "Pieria is running: " + stub.baseUrl() + "/console/" and "pieria harness install claude-code"
}
@Test void setupSucceedsWhenTheModelProviderIsDown()  // health 200 {"status":"up","db":"up","modelProvider":"down"} → exit 0, no "ollama" (case-insensitive) in output
@Test void rerunIsIdempotent()                         // second run: same compose.yaml bytes, exit 0, no adoption prompt
@Test void adoptionNeedsYesWithoutATerminal()          // ls: pieria from /srv/old → exit 1, message names /srv/old, no "up" call
@Test void adoptionWithYesCopiesUserFilesAndStarts()   // old dir with compose.override.yaml → copied, "Copied compose.override.yaml" printed, up called
@Test void composeFailureStopsBeforeTheHealthWait()    // up exits 1 → exit 1, "could not pull or start", no "port console" call
@Test void healthTimeoutPrintsEvidence()               // unreachable stub, --timeout 1 → exit 1, output has ps and logs text from fake
@Test void newerContainersBlockSetupUnlessForced()     // ps image tag v99.0.0.0, --image-tag v1.0.0.0 → exit 1 with guard message; --force → up called
@Test void checkOnlyRunsPreflight()                    // --check → "✓ Docker command" … no compose writes, no up
@Test void registryAndTagOverridesPersist()            // --registry mirror.example/team --image-tag v1.0.0.0 → managed.properties and compose.yaml carry both
```

- [ ] **Step 2: Run and see them fail** — `./gradlew :cli:test --tests '*ManagedStackTests' --tests '*SetupCommandTests'`; Expected: compilation failure.

- [ ] **Step 3: Implement `ManagedStack`, `StackLauncher`, `SetupCommand`; register it.**

- [ ] **Step 4: Run the tests and see them pass** (same command) — Expected: PASS.

- [ ] **Step 5: Commit** — `git commit -m "Add pieria setup to start a CLI-managed Docker stack"`

---

### Task 6: `start`, `stop`, `restart`, `logs` act on the stack

**Files:**
- Modify: `modules/cli/src/main/java/dev/alvo/pieria/cli/command/daemon/DaemonStartCommand.java`, `DaemonStopCommand.java`, `DaemonRestartCommand.java`, `DaemonLogsCommand.java`
- Create: `modules/cli/src/main/java/dev/alvo/pieria/cli/command/daemon/ManagedStackCommands.java` (shared not-set-up guard)
- Test: `modules/cli/src/test/java/dev/alvo/pieria/cli/command/daemon/LifecycleCommandTests.java`

**Interfaces:**
- Consumes: `ManagedStack`, `ComposeProject`, `Preflight`, `StackLauncher` (Tasks 3–5).
- Produces: `ManagedStackCommands.requireSetUp(ManagedStack stack, Optional<DockerCli> docker, Logger log) -> boolean`. It prints ``Pieria's containers are not managed by this CLI yet. Run `pieria setup`.``, plus ``A pieria Compose project runs from <dir>; `pieria setup` can take it over.`` when one exists, and returns false.

Behaviour:
- `start [--timeout <s>] [--force]`: preflight, then `launch(stack.settings(), …)`.
- `stop`: `stop`.
- `restart [--timeout <s>]`: preflight, `restart daemon`, then `awaitHealthy`.
- `logs [-f|--follow] [--tail <n>, default 200] [daemon|console, default daemon]`.
- Descriptions: "Start Pieria's containers.", "Stop Pieria's containers.", "Restart the Pieria daemon container.", "Show logs from Pieria's containers."
- Exit codes: 0 success, 1 failure or not set up.

- [ ] **Step 1: Write the failing tests**

```java
@Test void everyLifecycleCommandRefusesWithoutSetup()   // start/stop/restart/logs → exit 1, "Run `pieria setup`", no compose calls
@Test void notSetUpMentionsAnExistingManualProject()     // ls: pieria from /srv/old → message names /srv/old
@Test void startRerendersTheFileAndWaitsForHealth()      // stale compose.yaml text is replaced by the current render; up + port called
@Test void stopStopsWithoutRemovingAnything()            // calls end with " stop"; no call contains "down" or "volume"
@Test void restartRestartsTheDaemonAndWaits()            // "restart daemon" then "port console 8080"
@Test void logsDefaultsToTheDaemonAndTail200()           // "logs --tail 200 daemon"; with -f --tail 5 console → "logs --follow --tail 5 console"
```

- [ ] **Step 2: Run and see them fail** — `./gradlew :cli:test --tests '*LifecycleCommandTests'`; Expected: FAIL (the commands only print hints).

- [ ] **Step 3: Implement the four commands and `ManagedStackCommands`.**

- [ ] **Step 4: Run the tests and see them pass** (same command) — Expected: PASS.

- [ ] **Step 5: Commit** — `git commit -m "Make the lifecycle commands control the managed Docker stack"`

---

### Task 7: Containers in `pieria status`

**Files:**
- Modify: `modules/cli/src/main/java/dev/alvo/pieria/cli/command/daemon/DaemonStatusCommand.java`
- Test: `modules/cli/src/test/java/dev/alvo/pieria/cli/command/daemon/DaemonStatusCommandTests.java`

**Interfaces:**
- Consumes: `DockerCli.locate`, `ManagedStack`, `ComposeProject.containers`, `ManagedSettings`.

The command prints a `Containers:` section after the report, and also on the unreachable path, where the old `docker compose up -d` hint becomes ``Run `pieria start`.`` (or ``Run `pieria setup`.`` when not set up). Section lines:
- `  Docker: not found` when there is no Docker;
- `  not managed by this CLI (run \`pieria setup\`)` when not set up;
- per container, `  %-8s %s%s  %s`: service, state, ` (health)` when the health is non-empty, and the image tag;
- `  Registry override: <prefix>` and `  Image tag override: <tag>` when set.

Exit codes are unchanged (0/5/3).

- [ ] **Step 1: Write the failing tests**

```java
@Test void upDaemonShowsContainersAndTags()          // StubDaemon healthy + ps two containers → "daemon   running (healthy)  v0.3.0.0"
@Test void unreachableDaemonStillShowsContainers()   // unreachable URL, ps daemon "exited" → exit 3, "daemon   exited", "Run `pieria start`."
@Test void notSetUpSaysToRunSetup()                  // no compose.yaml → "not managed by this CLI"
@Test void overridesAreShown()                       // managed.properties with registry → "Registry override: mirror.example/team"
```

- [ ] **Step 2: Run and see them fail** — `./gradlew :cli:test --tests '*DaemonStatusCommandTests'`; Expected: FAIL.

- [ ] **Step 3: Implement.**

- [ ] **Step 4: Run the tests and see them pass** (same command) — Expected: PASS.

- [ ] **Step 5: Commit** — `git commit -m "Show the managed containers in pieria status"`

---

### Task 8: `pieria update` moves the containers with the CLI

**Files:**
- Modify: `modules/cli/src/main/java/dev/alvo/pieria/cli/command/update/UpdateCommand.java`
- Test: `modules/cli/src/test/java/dev/alvo/pieria/cli/command/update/UpdateCommandTests.java`

**Interfaces:**
- Consumes: `ManagedStack.locate().isSetUp()`; the swapped executable path `install.binDir().resolve(platform.exeName("pieria"))` already computed in `call()`.

Behaviour:
- After a successful swap, when `--cli-only` is not set and the stack is set up, `update` runs `<executable> start` with inherited stdio.
- If that start fails, it prints ``The CLI was updated, but the containers were not. Run `pieria start` to retry.`` and returns 1.
- When the stack is not set up, it prints ``Pieria's containers are not managed by this CLI. If you run them with Docker Compose yourself, update compose.yaml to <newVersion>.``
- `--dry-run` adds ``Would then run `pieria start`.`` when the stack is set up.
- The "Already up to date" path is unchanged and does not touch containers.
- New option: `--cli-only`, "Update only the CLI, not the containers."

- [ ] **Step 1: Write the failing tests** — the dist and install directories are temp dirs. The dist's `bin/pieria` is a shell script that appends `"$*"` to a marker file and exits with a code read from another file. `bin/version.txt` reads `v9.9.9.9`. Run with `--from <dist> --install-dir <install>`, and `user.home` set to a temp dir.

```java
@Test void updateStartsTheNewBinaryWhenTheStackIsManaged()   // compose.yaml present → marker contains "start", exit 0
@Test void cliOnlySkipsTheContainers()                       // --cli-only → no marker
@Test void unmanagedStackGetsTheManualHint()                 // no compose.yaml → no marker, hint printed
@Test void failedStartKeepsTheNewCliAndReportsIt()           // script exits 1 → exit 1, retry message, installed binary is the new one
```

- [ ] **Step 2: Run and see them fail** — `./gradlew :cli:test --tests '*UpdateCommandTests'`; Expected: FAIL.

- [ ] **Step 3: Implement.** If the platform swap step (macOS ad-hoc signing in `BinarySwapper`) rejects a script binary, follow what `BinarySwapperTests` does for its platform. Do not add a production switch.

- [ ] **Step 4: Run the tests and see them pass** (same command) — Expected: PASS.

- [ ] **Step 5: Commit** — `git commit -m "Update the managed containers together with the CLI"`

---

### Task 9: Installers and documentation

**Files:**
- Modify: `packaging/install.sh` (last line), `packaging/install.ps1` (matching line), `packaging/test-install.sh` (if it asserts the old line)
- Modify: `README.md` (Installation), `docs/DOCKER.md`, `AGENTS.md`

- [ ] **Step 1: Installers** — replace the closing Compose hint with ``Run `pieria setup` to start Pieria.`` Run `bash packaging/test-install.sh`; Expected: passes (update its expectation if it checks that line).

- [ ] **Step 2: README** — the Installation flow becomes: install the CLI, then `pieria setup`, then `pieria harness install …`. Mention `pieria setup --check` for diagnosing Docker.

- [ ] **Step 3: DOCKER.md** — lead with the CLI-managed path. Cover the managed directory (`<PIERIA_HOME>/compose/`), which files the CLI owns and which you own, adoption of a manual install, `--registry`, and `update --cli-only`. Keep the manual Compose section as the alternative. Point the repository-mount section at the managed directory's `compose.override.yaml`.

- [ ] **Step 4: AGENTS.md** — add a "Key design constraints" bullet: the CLI owns `compose.yaml`, pinned at build time to its own version; the user owns `compose.override.yaml` and `.env`; Compose always runs with `--project-name pieria` in the managed directory; the CLI never removes the data volume; containers newer than the CLI are not downgraded without `--force`.

- [ ] **Step 5: Commit** — `git commit -m "Document pieria setup as the way to install Pieria"`

---

### Task 10: Release smoke runs `pieria setup` against the published images

**Files:**
- Create: `.github/scripts/smoke-setup.sh`
- Modify: `.github/workflows/release.yml` (`release` job, after "Pin image tags and generate release checksums", before `action-gh-release`)

The script takes the Linux x86_64 CLI archive from `dist/` and the version, and runs:
- `docker logout ghcr.io`, so a private package fails the release.
- `HOME=$(mktemp -d)` and `PIERIA_HOME=` (blank).
- `pieria setup --yes --timeout 300`, `pieria status`, `pieria restart`, `pieria logs --tail 20`, `pieria stop`.

It also checks that the `image:` lines of the managed `compose.yaml` equal those of `dist/compose.yaml`, so the Gradle pin and the workflow pin cannot drift. On exit it runs `docker compose --project-name pieria down -v` and prints logs on failure (pattern from `smoke-compose.sh`).

- [ ] **Step 1: Write the script and the workflow step.**
- [ ] **Step 2: Verify locally what can be verified** — `bash -n .github/scripts/smoke-setup.sh`, and `actionlint .github/workflows/release.yml` if it is installed. Expected: no errors. The full run happens on the next tag.
- [ ] **Step 3: Run the whole suite** — `./gradlew test`; Expected: BUILD SUCCESSFUL.
- [ ] **Step 4: Commit** — `git commit -m "Smoke-test pieria setup against the published images, logged out"`

**Outside the code:** make `ghcr.io/valux/pieria-daemon` and `ghcr.io/valux/pieria-console` public in GitHub's package settings before the next release, or this smoke fails by design.
