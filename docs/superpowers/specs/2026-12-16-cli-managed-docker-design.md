# The CLI as the entry point: CLI-managed Docker stack — design

Status: draft for approval · 2026-12-16

## Intent

Today a new user installs the native `pieria` CLI with `packaging/install.sh` (or `install.ps1`),
then has to download the release's `compose.yaml` and `checksums.txt`, verify them, pick a directory,
and drive the stack with `docker compose` by hand. The CLI's lifecycle commands (`pieria start`,
`stop`, `restart`, `logs`) only print the Compose command to run, and `pieria update` updates the
CLI binary alone, so the CLI and the containers can drift to different releases.

The user wants the CLI to be the single entry point: install one native binary, run one command, and
Pieria is running. The CLI checks that Docker is usable, pulls the images from GHCR, starts the stack,
and from then on controls it. The goal is a simple onboarding path for new people.

"Set up" ends when the containers are running and the daemon answers. Model providers are out of
scope: the provider is configurable and the CLI must not assume any (in particular, not a local
Ollama).

## Goals

- `pieria setup` takes a machine with Docker and the CLI to a running, healthy Pieria in one command,
  with no other files to download.
- Clear, actionable failures when Docker is missing, not running, not permitted, too old, or when the
  published port is taken.
- `pieria start | stop | restart | logs` act on the stack instead of printing commands.
  `pieria status` also reports the containers.
- The CLI and the images are always the same release. `pieria update` moves both together.
- Re-running `setup` is safe and idempotent.
- A user who already runs the stack by hand from DOCKER.md can switch to CLI management and keep
  their data and their override/env settings.

## Non-goals

- Checking, configuring or suggesting model providers (Ollama or otherwise). After setup the CLI
  points at the console's Models page and `pieria models`; nothing more.
- Installing Docker. The CLI tells the user what to install; it never runs a package manager or `sudo`.
- Supporting a Docker API client, Podman's own `podman compose`, or nerdctl. Any engine that provides
  working `docker` and `docker compose` commands (Docker Desktop, Docker Engine, OrbStack, Colima)
  works because it is driven through those commands.
- Publishing to Docker Hub. GHCR stays the only registry; a registry override exists for mirrors.
- Removing Pieria or its data (no `uninstall`/`--purge` in this change). `docker compose down -v`
  stays the documented way.
- Managing repository mounts for `pieria onboard` (a future `pieria mount add` could write the
  override for the user).
- Remote Docker hosts (`DOCKER_HOST` pointing elsewhere). The environment is passed through to
  `docker` untouched, but health checks assume the stack publishes on this machine's loopback.
- Changing the images, the daemon, or the Compose service definitions themselves.

## Anti-goals (a failure even if it "works")

- **The CLI touches data.** No command in this change removes, recreates or migrates the `data`
  volume. Running `down -v` or `volume rm` from the CLI is out.
- **The CLI rewrites what the user owns.** `compose.override.yaml` and `.env` belong to the user. The
  CLI never edits them; the only write is the one-time copy during adoption (below), and only when the
  target file does not exist.
- **Silent version mismatch.** The containers never run a different release from the CLI without
  the user being told, and never an older one than the data was migrated by (see Downgrade guard).
- **Hanging silently.** Every long step (pull, start, waiting for health) prints progress and has a
  timeout; a failure prints the evidence (container state and the daemon's last log lines).
- **Silently fighting a user's manual stack.** If a `pieria` Compose project already runs from
  somewhere else, setup says so and asks before taking it over.

## Approaches considered

1. **Compose file built into the CLI, run through `docker compose`** — *chosen.* Each CLI build
   contains its own `compose.yaml` with the image tag set to the CLI's version. The CLI writes it into
   a directory it owns and runs `docker compose` there.
   - No download or checksum step at setup: the file arrived inside the binary the installer already
     verified.
   - The CLI and images cannot drift apart: one version stamp drives both.
   - Compose keeps doing what it does well — network, volume, restart policy, and picking up the
     user's `compose.override.yaml` and `.env` — so DOCKER.md's mount instructions keep working.
   - Cost: changing the Compose file needs a CLI release, and Compose v2 is required.
2. **CLI downloads `compose.yaml` from the GitHub release** at setup/update, verifying it against
   `checksums.txt`. Lets one CLI run any release's containers, but needs network and verification on
   every setup and reintroduces CLI/container version skew — the confusing state onboarding should
   avoid. Rejected.
3. **CLI drives Docker directly** (`docker run`/`network`/`volume`, or the Docker Engine API). Works
   without the Compose plugin, but reimplements Compose, diverges from the documented Compose path that
   existing users run, and a Docker API client fits poorly in the GraalVM native image. Rejected.

## Design

### The managed directory

The CLI owns one directory: `<PIERIA_HOME>/compose/`, where `PIERIA_HOME` resolves exactly as the
installer and `InstallLayout` already resolve it (`InstallHome.defaultHome`, or `$PIERIA_HOME`).

| File | Owner | Written by |
|------|-------|-----------|
| `compose.yaml` | CLI | every `setup`, `start` and `update`; overwritten without asking |
| `managed.properties` | CLI | `setup`; records the settings below so later commands reproduce them |
| `compose.override.yaml` | user | never by the CLI, except the one-time adoption copy |
| `.env` | user | never by the CLI, except the one-time adoption copy |

`compose.yaml` starts with a comment saying it is managed by `pieria`, that edits are overwritten,
and to put changes in `compose.override.yaml`.

`managed.properties` holds what a later command needs to render the same file: the registry prefix
(if overridden) and the image tag override (if any). The pinned version itself is not stored; it
always comes from the running CLI binary.

Every Compose call is

```
docker compose --project-directory <PIERIA_HOME>/compose --project-name pieria <args>
```

so Compose picks up `compose.yaml`, `compose.override.yaml` and `.env` from that directory by its own
rules, and the project name matches the `name: pieria` the release file already uses (and therefore
the existing `pieria_data` volume).

### The embedded Compose file

The Gradle build of `:cli` stages the repository's `compose.yaml` as a classpath resource (like the
harness templates and `version.txt` are staged today) with `${PIERIA_VERSION:-dev}` replaced at build
time:

- a release build (`-PpieriaVersion=<tag>`) pins the tag, e.g. `v0.3.0.0`;
- a build without `pieriaVersion` pins `dev`, the tag `packaging/docker/build.compose.yaml` produces
  for locally built images.

So the CLI itself does no version arithmetic to choose a tag. The release workflow's own pinning step
should take the published `dist/compose.yaml` from the same staging (one pinning path, not two) —
builder's call how.

At render time the CLI applies only two optional substitutions:

- **Registry prefix:** `--registry <prefix>` on `setup` (or `PIERIA_REGISTRY`) replaces
  `ghcr.io/valux` in both image references, for mirrors. Persisted in `managed.properties`.
- **Image tag:** a hidden `--image-tag <tag>` on `setup`, for testing a CLI against other images.
  Persisted in `managed.properties`; `setup --image-tag ''` clears it.
  `pieria status` shows when an override is active.

### Preflight checks

Run at the start of `setup`, and of `start`/`restart`/`update` when they will touch containers.
`pieria setup --check` runs only these and reports every result. They run in order; the first
failure stops with a message that says what is wrong and what to do:

1. **`docker` is on the PATH** (`docker.exe` on Windows). If not: say Pieria runs in Docker and give
   the install pointers for the platform — Docker Desktop on macOS/Windows (OrbStack or Colima as
   alternatives on macOS), Docker Engine on Linux.
2. **The engine answers** (`docker version --format '{{.Server.Version}}'`). If it fails, distinguish
   "permission denied" on the socket (Linux: add the user to the `docker` group, then log in again)
   from "cannot connect" (start Docker Desktop / the Docker service).
3. **Engine version ≥ 28.** DOCKER.md already requires it for loopback-only port publishing.
4. **Compose v2 is available** (`docker compose version --short`), at a minimum version that supports
   everything the CLI uses (`name:`, `ps --format json`, `--wait` if used). The builder picks the
   floor; 2.20 is a safe default.
5. **Port 8077 on 127.0.0.1 is free, or already ours.** "Ours" means the `pieria` project's console
   publishes it. Anything else listening (typically an old native Pieria daemon) stops setup with a
   pointer to DOCKER.md's migration section.

Model providers are not checked.

### `pieria setup`

```
pieria setup [--check] [--yes] [--registry <prefix>] [--timeout <duration>]
```

1. Preflight (above). With `--check`, stop here.
2. **Existing project detection** (`docker compose ls --all --format json`, project `pieria`):
   - none → continue;
   - managed by this directory → continue (re-run);
   - running from another directory (a manual DOCKER.md install) → **adoption**: show where it runs
     from and what will happen, ask for confirmation (`--yes` for non-interactive; without a TTY and
     without `--yes`, stop and say so). Then copy that directory's `compose.override.yaml` and `.env`
     into the managed directory when the managed directory has no file of that name, and report each
     copy. The old directory is left untouched; tell the user it is no longer used.
3. **Downgrade guard** (below).
4. Write `compose.yaml` and `managed.properties`.
5. `up -d --pull missing`, streaming Compose's progress output. Tags are pinned releases, so
   pulling only what is missing is enough, and `pieria start` keeps working offline. `up -d` recreates containers whose
   configuration changed (including adopted ones) and leaves the volume alone.
6. **Wait for health:** find the published console port (`docker compose port console 8080`, so a
   port changed in the override still works), then poll the daemon's health endpoint through it, the
   same way `pieria status` reaches the daemon, until it reports up or `--timeout` (default 2 min)
   passes. On timeout, print `docker compose ps` and the last ~40 lines of the daemon's log, and exit
   non-zero.
7. Print the next steps: the console URL, that model providers are configured in the console's Models
   page or with `pieria models`, and `pieria harness install <harness>` to wire a coding tool.

Re-running `setup` on a healthy stack ends at step 6 quickly and changes nothing.

### Lifecycle commands

The existing top-level commands change from printing hints to acting. Each one, when the managed
directory has no `compose.yaml`, does not guess: it says to run `pieria setup` (and, if a manual
`pieria` project is running elsewhere, that `setup` can take it over) and exits non-zero.

| Command | Does |
|---------|------|
| `pieria start` | re-renders `compose.yaml` from the running CLI, then `up -d` and the health wait. (`up`, not `start`, so a changed file or override is applied.) |
| `pieria stop` | `stop` — containers are kept, as DOCKER.md documents today |
| `pieria restart` | `restart daemon`, then the health wait |
| `pieria logs [-f] [--tail N] [daemon\|console]` | `logs`, defaulting to the daemon service and `--tail 200` |
| `pieria status` | the existing HTTP report, plus a "Containers" section from `ps --format json`: each service's state, health and image tag, and any registry/tag override. When the daemon does not answer, the container section is the useful part, so it is printed regardless. When Docker is absent, the section says so rather than failing the command. |

`--daemon-url` keeps working on `status` for daemons not managed by the CLI.

### `pieria update`

After swapping the CLI binary (unchanged), `update` moves the containers to the new release when the
CLI manages them:

- If the managed directory has a `compose.yaml`, `update` runs the **new** binary with a hidden
  subcommand that re-renders the Compose file, applies the downgrade guard, `pull`s, `up -d`s and
  waits for health — the new binary is the one that carries the new file. Its output is shown as
  part of `update`.
- `--cli-only` skips the containers.
- If the CLI does not manage the stack, `update` prints today's hint about updating a manual Compose
  install.
- A failure in the container step leaves the new CLI in place, reports the failure, and says that
  `pieria start` retries it.

### Downgrade guard

Flyway migrations are forward-only, so starting an older daemon on data a newer one migrated breaks
the stack. Before writing a Compose file, the CLI compares its pinned tag with the version the running
(or last created) daemon container carries — the image's `org.opencontainers.image.version` label,
which the release workflow already sets. If the containers are newer, it stops and tells the user to
update the CLI to that release (`pieria update --version <tag>`). `--force` proceeds anyway with a
warning. The guard is skipped when either side is `dev` or not a release tag.

### Registry

Images stay on `ghcr.io/valux/pieria-{daemon,console}`, already multi-arch. Anonymous pulls of public
GHCR packages are not rate-limited the way Docker Hub's are. **Prerequisite:** both GHCR packages must
be public; the release smoke test should pull them logged out to catch a private package before users
do.

### Installers and docs

- `install.sh` / `install.ps1`: the last line becomes "Run `pieria setup` to start Pieria." The
  installers do not run setup themselves.
- README "Installation": install the CLI, then `pieria setup`, then `pieria harness install …`.
- DOCKER.md: lead with the CLI-managed path; keep the manual Compose instructions as the alternative
  and document adoption, the managed directory, and which files the user owns.
- AGENTS.md: a constraint bullet — the CLI owns `compose.yaml` and pins it to its own version; the
  user owns `compose.override.yaml` and `.env`; the CLI never touches the data volume.

### Testing

- No production test seams (AGENTS.md). The CLI finds `docker` on the `PATH`; tests put a fake
  `docker` script first on the `PATH` of the test JVM (set in the Gradle `test` task, as
  `PIERIA_DAEMON_URL` already is) that records its arguments and answers from a scenario the test
  writes. The daemon health endpoint is a throwaway localhost stub, as existing CLI tests do.
- Cover: each preflight failure and its message; fresh setup; re-run; adoption with and without
  existing override/`.env` in the managed directory; refusal without TTY and `--yes`; downgrade guard
  and `--force`; health timeout output; lifecycle commands without a managed directory; `update` with
  and without a managed stack and with `--cli-only`.
- The real end-to-end path belongs in the release workflow's smoke: run `pieria setup` against the
  images just built (via the hidden tag override) instead of raw `docker compose`, then `status`,
  `restart`, `stop`.

## Left to the builder

- The exact Compose version floor and which Compose features (`--wait` vs. polling) to use.
- How the Gradle staging and the release workflow share one pinning step.
- The hidden subcommand's name and how `update` invokes the new binary on each platform (Windows
  replaces a running executable differently; `BinarySwapper` already handles the swap).
- How the fake `docker` keeps scenarios isolated if CLI tests run in parallel.
- Wording of every message, within the requirements above.
