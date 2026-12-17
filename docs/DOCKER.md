# Run Pieria with Docker

Pieria runs as two containers, the daemon and the console, from images on the GitHub Container Registry. The `pieria` CLI installs and controls them. Use Docker Engine 28 or newer for loopback-only port publishing and Docker Compose 2.21 or newer. Docker Desktop, OrbStack and Colima provide both. [Docker port publishing](https://docs.docker.com/engine/network/port-publishing/)

## Start Pieria with the CLI

Install the CLI (see the README), then run:

```sh
pieria setup
```

`setup` checks that Docker can run Pieria, writes the Compose file built into the CLI, pulls the images and starts them, and waits until the daemon answers. Run `pieria setup --check` to see each check without starting anything. Re-running `setup` is safe.

Open [the Pieria console](http://127.0.0.1:8077/console/) or run `pieria status`. The daemon, console, CLI and MCP API use the same published endpoint. The console container publishes port 8077 on IPv4 loopback. The daemon listens on the Compose network and checks the original `Host` and `Origin`. Both images support Linux AMD64 and ARM64.

| Command | Does |
|---------|------|
| `pieria start` | Writes the Compose file again and starts the containers |
| `pieria stop` | Stops the containers and keeps them and their data |
| `pieria restart` | Restarts the daemon, for settings that apply at startup |
| `pieria logs [-f] [--tail N] [daemon\|console]` | Shows container logs |
| `pieria status` | Reports the daemon and the containers |
| `pieria update` | Updates the CLI, then moves the containers to the same release. `--cli-only` skips the containers |

### Files the CLI manages

The CLI keeps the stack in `<PIERIA_HOME>/compose/` (`~/.local/share/pieria/compose` on macOS and Linux, `%LOCALAPPDATA%\Pieria\compose` on Windows) and runs Compose there with project name `pieria`.

| File | Owner |
|------|-------|
| `compose.yaml` | The CLI. It is pinned to the CLI's release and rewritten by `setup`, `start` and `update`; do not edit it |
| `managed.properties` | The CLI. It records `setup` options such as `--registry` |
| `compose.override.yaml` | You. Put mounts and other changes here |
| `.env` | You. Set Compose variables such as `PIERIA_OLLAMA_URL` here |

The CLI never removes the data volume. It also refuses to start images older than the release the running containers came from, because database migrations only go forward; update the CLI instead, or pass `--force`.

To pull from a mirror, run `pieria setup --registry <prefix>`, or set `PIERIA_REGISTRY`. The prefix replaces `ghcr.io/valux`.

### Take over a manual Compose install

If you already run Pieria with Docker Compose from another directory, `pieria setup` finds the `pieria` project and asks before taking it over (`--yes` skips the question). It copies that directory's `compose.override.yaml` and `.env` when the managed directory has none yet, then recreates the containers from the managed directory. The `pieria_data` volume and your data stay. The old directory is no longer used. Compose resolves relative paths in `compose.override.yaml` (`./repo`, `../repo`) against the managed directory, so `setup` warns when it copies an override that uses them; change such mounts to absolute paths.

## Run Compose yourself

You can also run the stack without the CLI. Download the release's `compose.yaml` and `checksums.txt` into a dedicated directory. The Compose file pins both images to the same release. Verify the download against `checksums.txt`, then run these commands in that directory.

```sh
docker compose pull
docker compose up -d
docker compose logs -f daemon
```

`docker compose stop` stops the stack. Run `docker compose restart daemon` after saving settings that require a restart. To upgrade the containers, replace `compose.yaml` with the verified file from the desired release, then run `docker compose pull` and `docker compose up -d`. Keep the same Compose project and data volume. Run `pieria update --cli-only --version <release-tag>` to match the CLI to that release.

## Model providers

A fresh database seeds its Ollama provider with `http://host.docker.internal:11434`. Set `PIERIA_OLLAMA_URL` in the `.env` of the managed directory (or of your Compose directory) before first start to use another URL reachable from the daemon container.

Docker Desktop resolves `host.docker.internal` to the host. The Compose file also maps that name to the host gateway on Linux. Make Ollama listen on an address reachable from the Docker bridge with `OLLAMA_HOST`. On Linux, use the bridge-facing host address or configure the host firewall to limit access if you bind all interfaces. Pull models for your host platform and assign them under Models if the seeded model names are unavailable. [Docker Desktop networking](https://docs.docker.com/desktop/features/networking/) · [Ollama host configuration](https://docs.ollama.com/faq)

Existing databases keep their saved model providers and slot assignments. If a restored provider points to host loopback, open Models, edit its Base URL and re-enter its API key. A local Ollama installation uses the placeholder key `ollama`. For example:

```sh
printf 'ollama\n' | pieria models provider update ollama --base-url http://host.docker.internal:11434 --api-key-stdin
```

## Mount a repository for onboarding

Add `compose.override.yaml` to the managed directory (or next to `compose.yaml` if you run Compose yourself). Give the daemon read access to the repository through a read-only mount. The host path must be accessible to Docker.

```yaml
services:
  daemon:
    environment:
      GIT_CONFIG_COUNT: "1"
      GIT_CONFIG_KEY_0: safe.directory
      GIT_CONFIG_VALUE_0: /repositories/project
    volumes:
      - type: bind
        source: /absolute/host/path/to/project
        target: /repositories/project
        read_only: true
```

Run `pieria start` (or `docker compose up -d`) to apply it. From inside the host project, run:

```sh
pieria onboard --path-map "/absolute/host/path/to/project" /repositories/project
```

The CLI resolves the profile and project configuration from the host checkout. `--path-map` maps file and directory targets to Linux paths in the daemon container. You can repeat it for different mounts. Web URL targets and browser document uploads work without repository mounts. The `safe.directory` entry lets Git read this explicitly trusted checkout when the host and container user IDs differ. For additional trusted repositories, increment `GIT_CONFIG_COUNT` and add the next numbered key and value.

## Move an existing native installation

1. **Locate the live data and configuration.** Before stopping the old daemon, record its `databasePath` and `setup.configDir` from `http://127.0.0.1:8077/pieria-status`. Check the old service's launch arguments for `pieria.app-data.root` and any custom `pieria.harvest.root`. The app-data root contains `documents/` and normally `harvesters/`. The previous Windows installer used `%LOCALAPPDATA%\Pieria\data` and `%APPDATA%\Pieria` for data and config.
2. **Stop the native daemon and disable its startup entry.** For the default macOS service run `launchctl bootout "gui/$(id -u)/dev.alvo.pieria.daemon"`; on Linux run `systemctl --user disable --now pieria-daemon.service`. On Windows stop and disable the `PieriaDaemon` Scheduled Task. For a manually started daemon, use its process supervisor or the old CLI. Confirm it has exited before taking the backup.
3. **Take a consistent backup.** With the old daemon stopped, copy the data and configuration directories to a backup. Include the SQLite database and harvester directory if either was configured outside the data root. If SQLite's `-wal` or `-shm` files remain, copy them with the database. Make a separate working copy for the restore. In that copy, put the database at `pieria.db` in the root, with its companion files and the `documents/` and `harvesters/` directories beside it. Put the old config directory's contents under `config/`. Use an uncompressed tar of that layout from inside the working copy, for example `tar -cf ../pieria-restore.tar .`.
4. **Update host-specific settings in the working copy before archiving.** In `config/pieria.properties`, remove old absolute database, app-data, runtime, log, console, native-library and bundled-harvester path overrides, or convert custom settings to container-visible paths. Review third-party harvesters for Linux compatibility and update any source configuration that names a host path. Keep the backup for rollback because startup may apply Flyway migrations.
5. **Restore into a fresh Compose volume with the daemon stopped.** With the default project name, these commands create and populate `pieria_data`. If you renamed the project, substitute the volume name shown by `docker volume ls` or by inspecting the daemon container. Use the release's daemon image tag for the one-off restore container.

   ```sh
   docker compose create daemon
   docker compose run --rm -T --no-deps --user 0 --entrypoint sh daemon \
     -c 'tar -xf - -C /var/lib/pieria && chown -R 10001:10001 /var/lib/pieria' \
     < /absolute/path/to/pieria-restore.tar
   docker compose up -d
   ```

   On Windows, run the restore command with file redirection from Command Prompt, or mount the tar file read-only with `docker compose run --volume` and give its container path to `tar -xf`.

6. **Verify the installation.** Run `pieria status`, browse existing memories, and open an existing document original. Update the saved model provider URL as needed. Install the new CLI and rerun `pieria harness install claude-code`, `pieria harness install codex`, or `pieria harness install opencode` for each previously wired project or user scope. Restart each harness so it launches `pieria mcp`.

The restore runs Compose by hand from the directory holding the release's `compose.yaml`. Afterwards, run `pieria setup --yes` to let the CLI manage the restored stack.

To roll back, stop Compose with `docker compose stop` and restart the old native daemon with the original backup. If you reinstalled the CLI into the same directory, use the original release's CLI and rerun its harness setup.


## First release

Set both GitHub Container Registry packages to public after the workflow's first publication so workstations can pull without signing in. Subsequent releases reuse those packages. [GitHub Container Registry visibility](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-container-registry)
