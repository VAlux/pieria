#!/usr/bin/env bash
# Run against a scratch Compose project and volume.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
export PIERIA_SMOKE_ROOT
PIERIA_SMOKE_ROOT="$(mktemp -d)"
export PIERIA_OLLAMA_URL=http://fake-model:8080
project="pieria-smoke-$$"
compose=(docker compose -p "$project" -f compose.yaml -f "$PIERIA_SMOKE_ROOT/compose.smoke.yaml")
cleanup() {
  rc=$?
  if ((rc)); then "${compose[@]}" logs --no-color >&2 || true; fi
  "${compose[@]}" down -v --remove-orphans || true
  rm -rf "$PIERIA_SMOKE_ROOT"
}
trap cleanup EXIT

mkdir -p "$PIERIA_SMOKE_ROOT/host-project" "$PIERIA_SMOKE_ROOT/backup"
chmod 755 "$PIERIA_SMOKE_ROOT" "$PIERIA_SMOKE_ROOT/host-project"
git -C "$PIERIA_SMOKE_ROOT/host-project" init -q
git -C "$PIERIA_SMOKE_ROOT/host-project" remote add origin https://example.org/team/smoke-profile.git
printf 'class Widget { int value() { return 42; } }\n' > "$PIERIA_SMOKE_ROOT/host-project/Widget.java"
printf 'class Ignored { String value() { return "ignored file"; } }\n' > "$PIERIA_SMOKE_ROOT/host-project/Ignored.java"
printf 'Ignored.java\n' > "$PIERIA_SMOKE_ROOT/host-project/.gitignore"
cp .github/scripts/fake-model.py "$PIERIA_SMOKE_ROOT/model.py"
cat > "$PIERIA_SMOKE_ROOT/compose.smoke.yaml" <<'YAML'
services:
  daemon:
    depends_on:
      - fake-model
    environment:
      GIT_CONFIG_COUNT: "1"
      GIT_CONFIG_KEY_0: safe.directory
      GIT_CONFIG_VALUE_0: /repositories/smoke
    volumes:
      - ${PIERIA_SMOKE_ROOT}/host-project:/repositories/smoke:ro
  fake-model:
    image: python:3.13-alpine
    command: ["python", "/tmp/model.py", "0.0.0.0", "8080"]
    volumes:
      - ${PIERIA_SMOKE_ROOT}/model.py:/tmp/model.py:ro
YAML

base=http://127.0.0.1:8077
profile="$base/v1/profiles/smoke-profile"
json() {
  curl --fail-with-body -sS -H 'Content-Type: application/json' "$@"
}
wait_ready() {
  for _ in $(seq 1 90); do
    if curl -fsS "$base/pieria-health" > /dev/null 2>&1; then return; fi
    sleep 1
  done
  echo "Compose daemon did not become healthy." >&2
  return 1
}

"${compose[@]}" up -d
wait_ready
json "$base/pieria-status" | jq -e --arg version "$PIERIA_VERSION" \
  '.status == "ready" and .vectorSearch and .dockerMode and (.restart.supported | not) and .daemonVersion == $version'
console_id="$("${compose[@]}" ps -q console)"
daemon_id="$("${compose[@]}" ps -q daemon)"
test "$(docker inspect "$daemon_id" --format '{{len .HostConfig.PortBindings}}')" = 0
daemon_image="$(docker inspect "$daemon_id" --format '{{.Image}}')"
console_image="$(docker inspect "$console_id" --format '{{.Image}}')"
test "$(docker image inspect "$daemon_image" --format '{{.Architecture}}')" = "$PIERIA_IMAGE_ARCH"
test "$(docker image inspect "$console_image" --format '{{.Architecture}}')" = "$PIERIA_IMAGE_ARCH"
test "$(docker port "$console_id" 8080/tcp)" = '127.0.0.1:8077'
"${compose[@]}" exec -T daemon sh -c 'test ! -w /repositories/smoke && git -C /repositories/smoke ls-files -o --exclude-standard | grep -qx Widget.java'
test -z "$("${compose[@]}" exec -T daemon git -C /repositories/smoke ls-files -o --exclude-standard Ignored.java)"

curl -fsS "$base/console/p/smoke-profile/documents" > "$PIERIA_SMOKE_ROOT/console.html"
asset="$(sed -n 's/.*src="\(\/console\/assets\/[^"]*\.js\)".*/\1/p' "$PIERIA_SMOKE_ROOT/console.html" | head -n1)"
test -n "$asset"
curl -fsS "$base$asset" >/dev/null
for header in 'Host: outside.invalid' 'Origin: https://outside.invalid'; do
  test "$(curl -sS -o /dev/null -w '%{http_code}' -H "$header" "$base/pieria-status")" = 403
done
json -X PUT "$profile" >/dev/null
json -X POST -d '{"type":"fact","content":"Persistent container smoke memory"}' "$profile/memories" >/dev/null
printf 'Original uploaded through Nginx.\n' > "$PIERIA_SMOKE_ROOT/fixture.txt"
document="$(curl --fail-with-body -sS -H "Origin: $base" -F "file=@$PIERIA_SMOKE_ROOT/fixture.txt" \
  "$profile/documents" | jq -er '.[0].documentId')"
json -X PUT -d '{"values":{"pieria.retrieval.rerank-window":"12"},"acknowledgeDestructive":false}' "$base/v1/config" > /dev/null
json "$base/v1/config" | jq -e '.restartCommand == "docker compose restart daemon"'
json "$base/v1/models/providers" | jq -e --arg url "$PIERIA_OLLAMA_URL" 'any(.[]; .baseUrl == $url)'
json "$base/v1/harvesters" | jq -e 'any(.harvesters[]; .id == "html" and .bundled)'
json -X POST -d '{"id":"fixture-site","harvester":"html","config":{"seeds":["http://fake-model:8080/fixture"],"allowPrivate":true}}' \
  "$profile/sources" >/dev/null
json -X POST "$profile/sources/fixture-site/check" | jq -e '.ok'

# Require a vector retrieval hit from the fake provider's embedding.
for _ in $(seq 1 45); do
  if json -d '{"query":"unrelated keyword","mode":"evidence"}' "$profile/recall" \
    | jq -e 'any(.channels[]; .channel == "direct_vector" and .hits > 0 and (.failed | not))'; then
    break
  fi
  sleep 1
done
json -d '{"query":"unrelated keyword","mode":"evidence"}' "$profile/recall" \
  | jq -e 'any(.channels[]; .channel == "direct_vector" and .hits > 0 and (.failed | not))'

task="$(json -d '{"sources":[{"type":"source-code","root":"/repositories/smoke","reindex":false}],"enrichGraph":false}' \
  "$profile/onboard/async" | jq -er .taskId)"
for _ in $(seq 1 60); do
  json "$base/v1/tasks/$task" > "$PIERIA_SMOKE_ROOT/task.json"
  case "$(jq -r .status "$PIERIA_SMOKE_ROOT/task.json")" in
    SUCCEEDED) break ;;
    FAILED|CANCELLED) cat "$PIERIA_SMOKE_ROOT/task.json"; exit 1 ;;
  esac
  sleep 1
done
jq -e '.status == "SUCCEEDED" and .result.symbols > 0 and .result.sources[0].documents == 1 and (.result.errors | length == 0)' \
  "$PIERIA_SMOKE_ROOT/task.json"

if [[ "$PIERIA_IMAGE_ARCH" == amd64 ]]; then
  tar -xzf dist/pieria-cli-linux-x86_64.tar.gz -C "$PIERIA_SMOKE_ROOT"
  cli="$PIERIA_SMOKE_ROOT/bin/pieria"
  (
    cd "$PIERIA_SMOKE_ROOT/host-project"
    "$cli" onboard --source-code --path-map "$PWD" /repositories/smoke --no-enrich-graph
    "$cli" status
  )
  python3 .github/scripts/smoke-reconnect.py "$cli" "$base" "${compose[@]}"
else
  "${compose[@]}" up -d --force-recreate --no-deps daemon
fi
wait_ready
test "$("${compose[@]}" ps -q console)" = "$console_id"
test "$("${compose[@]}" ps -q daemon)" != "$daemon_id"

# Save a clean copy of the database and companion files, then restore into a fresh volume.
"${compose[@]}" stop daemon
volume="${project}_data"
docker run --rm -v "$volume:/data:ro" python:3.13-alpine tar -C /data -cf - . \
  > "$PIERIA_SMOKE_ROOT/backup/native-layout.tar"
"${compose[@]}" down -v
"${compose[@]}" create daemon
"${compose[@]}" run --rm -T --no-deps --user 0 --entrypoint sh daemon \
  -c 'tar -xf - -C /var/lib/pieria && chown -R 10001:10001 /var/lib/pieria' \
  < "$PIERIA_SMOKE_ROOT/backup/native-layout.tar"
"${compose[@]}" up -d
wait_ready
json "$profile/memories" | jq -e 'any(.memories[]; .content == "Persistent container smoke memory")'
curl -fsS "$profile/documents/$document/original" | cmp - "$PIERIA_SMOKE_ROOT/fixture.txt"
"${compose[@]}" exec -T daemon cat /var/lib/pieria/config/pieria.properties | grep -qx 'pieria.retrieval.rerank-window=12'
