#!/usr/bin/env bash
set -euo pipefail

# Build the Pieria daemon and console images locally, tagged :dev (the tag a CLI built without
# -PpieriaVersion runs), and optionally recreate the running stack from them.
#
# Usage: scripts/build_local_container.sh [--start] [--no-cache] [daemon|console ...]
#   --start      after building, recreate the containers with `pieria start`
#                (`pieria restart` would keep the old image)
#   --no-cache   build without the Docker layer cache
#   daemon, console  build only these services (default: both)

usage() {
  sed -n '4,12p' "$0" | sed 's/^# \{0,1\}//'
}

start=false
build_args=()
services=()
for arg in "$@"; do
  case "$arg" in
    --start) start=true ;;
    --no-cache) build_args+=(--no-cache) ;;
    daemon|console) services+=("$arg") ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $arg" >&2; usage >&2; exit 2 ;;
  esac
done

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root"

if ! command -v docker >/dev/null 2>&1; then
  echo "docker is not on PATH." >&2
  exit 1
fi
if ! docker info >/dev/null 2>&1; then
  echo "Docker is not running. Start Docker Desktop (or your Docker engine) and try again." >&2
  exit 1
fi

tag="${PIERIA_VERSION:-dev}"
[[ ${#services[@]} -eq 0 ]] && services=(daemon console)

# Plain `docker build` per image; the Dockerfiles, context and tags are the ones in
# packaging/docker/build.compose.yaml.
#
# If a build tags its image ("naming to ...") but never returns, the cause is the daemon, not this
# script or Compose: seen with Colima (Docker 28.4, buildx 0.25), dockerd kept spinning in buildkit's
# build-history provenance (ProvenanceCreator walking the build cache via ExportTo), and
# `docker buildx history ls` listed the build as Running long after. Cancelling the client does not
# stop it. The image is usable; restart dockerd (`colima ssh -- sudo systemctl restart docker`)
# and run `docker builder prune -af` before building again.
for service in "${services[@]}"; do
  image="ghcr.io/valux/pieria-${service}:${tag}"
  echo "Building $image ..."
  docker build ${build_args[@]+"${build_args[@]}"} \
    --file "packaging/docker/${service}.Dockerfile" \
    --build-arg "PIERIA_VERSION=${tag}" \
    --tag "$image" \
    .
done

docker images --format '{{.Repository}}:{{.Tag}}  {{.CreatedSince}}' \
  | grep -E "^ghcr\.io/valux/pieria-(daemon|console):${tag} " || true

if [[ "$start" == true ]]; then
  if ! command -v pieria >/dev/null 2>&1; then
    echo "pieria CLI is not on PATH; run 'pieria start' once it is installed." >&2
    exit 1
  fi
  echo "Recreating the containers with 'pieria start' ..."
  pieria start
else
  echo "Done. Run 'pieria start' to recreate the containers from the new images."
fi
