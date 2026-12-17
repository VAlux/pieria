#!/usr/bin/env bash
# Run the released Linux CLI's `pieria setup` against the images just published, logged out of GHCR,
# so a private package or a broken setup fails the release before it is created.
# Usage: smoke-setup.sh <dist-dir> <version>
set -euo pipefail
dist="$(cd "${1:?usage: smoke-setup.sh <dist-dir> <version>}" && pwd)"
version="${2:?usage: smoke-setup.sh <dist-dir> <version>}"

root="$(mktemp -d)"
export HOME="$root/home" PIERIA_HOME="" PIERIA_REGISTRY=""
mkdir -p "$HOME"
tar -xzf "$dist/pieria-cli-linux-x86_64.tar.gz" -C "$root" bin/pieria bin/version.txt
pieria="$root/bin/pieria"
# The CLI's install root is the parent of the bin directory it runs from.
managed="$root/compose"
compose=(docker compose --project-directory "$managed" --project-name pieria)

cleanup() {
  rc=$?
  if [[ -f "$managed/compose.yaml" ]]; then
    if ((rc)); then "${compose[@]}" logs --no-color >&2 || true; fi
    "${compose[@]}" down -v --remove-orphans || true
  fi
  rm -rf "$root"
  exit "$rc"
}
trap cleanup EXIT

docker logout ghcr.io >/dev/null 2>&1 || true

[[ "$(tr -d '[:space:]' < "$root/bin/version.txt")" == "$version" ]] \
  || { echo "The CLI archive is not version $version." >&2; exit 1; }

"$pieria" setup --check
"$pieria" setup --yes --timeout 300

# The Gradle build and the release workflow pin the Compose file separately; they must agree.
diff <(grep 'image:' "$dist/compose.yaml") <(grep 'image:' "$managed/compose.yaml")

"$pieria" status
"$pieria" restart --timeout 300
"$pieria" logs --tail 20
"$pieria" stop
echo "pieria setup smoke passed for $version"
