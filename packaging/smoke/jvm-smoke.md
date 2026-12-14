# Packaging smoke tests

The release workflow tests both Compose images on Linux AMD64 and ARM64. It also installs and updates each native CLI archive and opens an MCP session with the resulting executable.

To build the images from the checkout and inspect the daemon:

```sh
docker compose -f compose.yaml -f packaging/docker/build.compose.yaml up --build -d
curl http://127.0.0.1:8077/pieria-status
```

For an isolated smoke test with a fake model provider, see `.github/scripts/smoke-compose.sh` and the inputs supplied by the release workflow.
