#!/usr/bin/env bash
set -euo pipefail

# Pieria installer for macOS (Apple Silicon) and Linux.
#
# Downloads the checksummed Pieria CLI and links it onto PATH.
# Windows uses install.ps1.

REPO="${PIERIA_REPO:-VAlux/pieria}"
VERSION="${PIERIA_VERSION:-latest}"
PIERIA_HOME="${PIERIA_HOME:-$HOME/.local/share/pieria}"
BIN_DIR="${PIERIA_BIN_DIR:-$HOME/.local/bin}"
BASE_URL="${PIERIA_BASE_URL:-}"   # override download host (releases mirror / local testing)
DRY_RUN=0
# Normalized to 0/1 up front: the arithmetic test below re-evaluates its operand
# as a variable name, so a word like "true" would abort the script under `set -u`.
case "${PIERIA_ALLOW_UNSUPPORTED:-0}" in
	1|y|yes|true|TRUE|True) ALLOW_UNSUPPORTED=1 ;;
	*) ALLOW_UNSUPPORTED=0 ;;
esac

# Platforms the release workflow actually builds (.github/workflows/release.yml).
# Anything else has no asset to download, so the install is stopped up front
# rather than left to surface as a 404 that reads like a network problem.
SUPPORTED_PLATFORMS="macos-aarch64 linux-x86_64 windows-x86_64"

usage() {
	cat <<'USAGE'
Usage: install.sh [options]

Installs the Pieria CLI for the host platform.

Options:
  --version TAG     Release tag to install (default: latest)
  --home PATH       Install root for binaries (default: ~/.local/share/pieria)
  --bin-dir PATH    Directory linked onto PATH (default: ~/.local/bin)
  --allow-unsupported
                    Attempt the install on a platform with no published release
                    build (pair with PIERIA_BASE_URL to serve your own archive)
  --dry-run         Print the steps and resolved URLs without changing anything
  -h, --help        Show this help

Environment overrides: PIERIA_REPO, PIERIA_VERSION, PIERIA_HOME, PIERIA_BIN_DIR,
PIERIA_BASE_URL, PIERIA_ALLOW_UNSUPPORTED.
USAGE
}

log()  { printf '==> %s\n' "$*"; }
warn() { printf 'warning: %s\n' "$*" >&2; }
die()  { printf 'error: %s\n' "$*" >&2; exit 1; }

while (($#)); do
	case "$1" in
		--version) VERSION="$2"; shift 2 ;;
		--home) PIERIA_HOME="$2"; shift 2 ;;
		--bin-dir) BIN_DIR="$2"; shift 2 ;;
		--no-service) shift ;;
		--allow-unsupported) ALLOW_UNSUPPORTED=1; shift ;;
		--dry-run) DRY_RUN=1; shift ;;
		-h|--help) usage; exit 0 ;;
		*) echo "Unknown option: $1" >&2; usage >&2; exit 64 ;;
	esac
done

# --- platform detection ------------------------------------------------------
# Maps uname to the os-arch slug used by release assets and packaging/native/.
detect_platform() {
	local os arch
	case "$(uname -s)" in
		Darwin) os="macos" ;;
		Linux)  os="linux" ;;
		*) die "unsupported OS '$(uname -s)'. Windows: use install.ps1." ;;
	esac
	case "$(uname -m)" in
		arm64|aarch64) arch="aarch64" ;;
		x86_64|amd64)  arch="x86_64" ;;
		*) die "unsupported architecture '$(uname -m)'." ;;
	esac
	printf '%s-%s' "$os" "$arch"
}

# Preflight: stop before any download when the detected platform has no release
# build. --allow-unsupported keeps the old best-effort behaviour for anyone
# serving a self-built archive through PIERIA_BASE_URL.
require_supported_platform() {
	local platform="$1"
	case " $SUPPORTED_PLATFORMS " in
		*" $platform "*) return 0 ;;
	esac
	if ((ALLOW_UNSUPPORTED)); then
		warn "no release build is published for '$platform'; continuing because --allow-unsupported was given."
		return 0
	fi
	die "no release build for '$platform'.
Published platforms: ${SUPPORTED_PLATFORMS// /, }.
Build from source with './gradlew :cli:cliDist', or re-run with
--allow-unsupported (set PIERIA_BASE_URL to serve your own archive)."
}

# --- download helpers --------------------------------------------------------
DOWNLOADER=""
if command -v curl >/dev/null 2>&1; then
	DOWNLOADER="curl"
elif command -v wget >/dev/null 2>&1; then
	DOWNLOADER="wget"
else
	die "need curl or wget to download release assets."
fi

fetch() {  # fetch <url> <dest>
	local url="$1" dest="$2"
	if ((DRY_RUN)); then
		echo "download $url -> $dest"
		return 0
	fi
	if [[ "$DOWNLOADER" == "curl" ]]; then
		# Pin to https for remote downloads; relax for http/file used in local testing.
		local proto_opt=()
		[[ "$url" == https://* ]] && proto_opt=(--proto '=https')
		log "download $url -> $dest"
		curl -fSL "${proto_opt[@]+"${proto_opt[@]}"}" --retry 3 -o "$dest" "$url"
	else
		wget -q -O "$dest" "$url"
	fi
}

# Resolve the release base URL. A pinned tag uses .../download/<tag>/; "latest"
# uses GitHub's .../latest/download/ redirect. PIERIA_BASE_URL overrides both.
release_base() {
	if [[ -n "$BASE_URL" ]]; then
		printf '%s' "${BASE_URL%/}"
	elif [[ "$VERSION" == "latest" ]]; then
		printf 'https://github.com/%s/releases/latest/download' "$REPO"
	else
		printf 'https://github.com/%s/releases/download/%s' "$REPO" "$VERSION"
	fi
}

PLATFORM="$(detect_platform)"
require_supported_platform "$PLATFORM"
RELEASE_BASE="$(release_base)"
TARBALL="pieria-cli-${PLATFORM}.tar.gz"

log "platform:   $PLATFORM"
log "version:    $VERSION"
log "install to: $PIERIA_HOME"
log "link into:  $BIN_DIR"

if ((DRY_RUN)); then
	fetch "$RELEASE_BASE/$TARBALL" "$PIERIA_HOME/bin/pieria"
	fetch "$RELEASE_BASE/checksums.txt" checksums.txt
	log "Verify checksum and install the Pieria CLI."
	exit 0
fi

WORK="$(mktemp -d "${TMPDIR:-/tmp}/pieria-install.XXXXXX")"
STAGED=""
trap 'rm -rf "$WORK"; if [[ -n "$STAGED" ]]; then rm -f "$STAGED"; fi' EXIT

fetch "$RELEASE_BASE/$TARBALL" "$WORK/$TARBALL" || die "could not download $TARBALL for release '$VERSION'."
fetch "$RELEASE_BASE/checksums.txt" "$WORK/checksums.txt" || die "could not download checksums.txt."
expected="$(awk -v f="$TARBALL" '$2 == f || $2 == "*" f {print $1; exit}' "$WORK/checksums.txt")"
[[ -n "$expected" ]] || die "no checksum entry for $TARBALL."
if command -v shasum >/dev/null 2>&1; then
	actual="$(shasum -a 256 "$WORK/$TARBALL" | awk '{print $1}')"
else
	actual="$(sha256sum "$WORK/$TARBALL" | awk '{print $1}')"
fi
[[ "$actual" == "$expected" ]] || die "checksum mismatch for $TARBALL."
log "checksum verified"

tar -xzf "$WORK/$TARBALL" -C "$WORK" bin/pieria bin/version.txt
[[ -f "$WORK/bin/pieria" && ! -L "$WORK/bin/pieria" ]] || die "archive is missing bin/pieria."
mkdir -p "$PIERIA_HOME/bin" "$BIN_DIR"
install_bin="$(cd "$PIERIA_HOME/bin" && pwd -P)"
link_bin="$(cd "$BIN_DIR" && pwd -P)"
STAGED="$(mktemp "$install_bin/.pieria-install.XXXXXX")"
install -m 755 "$WORK/bin/pieria" "$STAGED"
if [[ "$PLATFORM" == macos-* ]]; then
	xattr -d com.apple.quarantine "$STAGED" 2>/dev/null || true
	codesign --force --sign - "$STAGED"
fi
mv -f "$STAGED" "$install_bin/pieria"
install -m 644 "$WORK/bin/version.txt" "$install_bin/version.txt"
if [[ "$link_bin" != "$install_bin" ]]; then
	ln -sfn "$install_bin/pieria" "$link_bin/pieria"
fi

log "Pieria CLI installed at $link_bin/pieria."
case ":$PATH:" in
	*":$link_bin:"*) ;;
	*) log "Add $link_bin to your PATH." ;;
esac
log "Start Pieria from the directory containing compose.yaml with 'docker compose up -d'."
