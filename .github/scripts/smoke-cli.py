"""Build release archives and exercise their real installer, updater, and stdio MCP."""
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import threading
import zipfile

from mcp_smoke import session


ROOT = Path.cwd()


class Fixture(SimpleHTTPRequestHandler):
    def check_identity(self):
        assert self.headers.get("X-Pieria-Client") == "gateway", self.headers
        assert self.headers.get("X-Pieria-Harness") == "codex", self.headers
        assert self.headers.get("X-Pieria-Channel") == "mcp", self.headers
        assert self.headers.get("X-Pieria-Client-Version") == os.environ["PIERIA_VERSION"], self.headers

    def send_memories(self):
        body = json.dumps({"memories": [{"id": "fixture", "type": "fact", "content": "CLI MCP smoke marker"}]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if not self.path.startswith("/v1/"):
            return super().do_GET()
        assert self.path == "/v1/profiles/smoke-profile/memories", self.path
        self.check_identity()
        self.send_memories()

    def do_POST(self):
        assert self.path == "/v1/profiles/smoke-profile/recall", self.path
        self.check_identity()
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert request["query"] == "fixture request", request
        assert request["includeSources"] == ["fixture-site"], request
        self.send_memories()


def package(platform):
    dist = ROOT / "dist"
    dist.mkdir(exist_ok=True)
    stage = ROOT / "modules/cli/build/distributions/pieria-cli/bin"
    windows = platform.startswith("windows-")
    binary = stage / ("pieria.exe" if windows else "pieria")
    if platform.startswith("macos-"):
        subprocess.run(["codesign", "--force", "--sign", "-", binary], check=True)
    archive = dist / f"pieria-cli-{platform}{'.zip' if windows else '.tar.gz'}"
    entries = [binary, stage / "version.txt"]
    if windows:
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as output:
            for entry in entries:
                output.write(entry, "bin/" + entry.name)
    else:
        with tarfile.open(archive, "w:gz") as output:
            for entry in entries:
                output.add(entry, "bin/" + entry.name)
    with archive.open("rb") as published:
        checksum = hashlib.file_digest(published, "sha256").hexdigest()
    (dist / "checksums.txt").write_text(f"{checksum}  {archive.name}\n", encoding="utf-8")
    return dist, binary.name


def smoke(platform):
    dist, binary = package(platform)
    with tempfile.TemporaryDirectory(prefix="pieria cli ") as temporary:
        home = Path(temporary) / "install"
        links = Path(temporary) / "links"
        repo = Path(temporary) / "worktree"
        repo.mkdir()
        subprocess.run(["git", "init", "-q"], check=True, cwd=repo)
        subprocess.run(["git", "remote", "add", "origin", "https://example.org/team/smoke-profile.git"],
                       check=True, cwd=repo)
        with ThreadingHTTPServer(("127.0.0.1", 0), partial(Fixture, directory=dist)) as server:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            url = f"http://127.0.0.1:{server.server_port}"
            env = dict(os.environ, PIERIA_BASE_URL=url, PIERIA_HARNESS="codex")
            env.pop("PIERIA_PROFILE", None)
            if platform.startswith("windows-"):
                install = ["pwsh", "-NoProfile", "-File", str(ROOT / "packaging/install.ps1"),
                           "-InstallDir", home, "-BaseUrl", url, "-NoPath"]
            else:
                install = ["bash", str(ROOT / "packaging/install.sh"), "--home", home, "--bin-dir", links]
            try:
                subprocess.run(install, check=True, env=env, timeout=60)
                executable = home / "bin" / binary
                assert set(path.name for path in executable.parent.iterdir()) == {binary, "version.txt"}
                code = subprocess.check_output([executable, "--version"], env=env, text=True, timeout=15)
                assert os.environ["PIERIA_VERSION"] in code, code
                subprocess.run([executable, "update", "--force", "--install-dir", home],
                               check=True, env=env, timeout=60, cwd=repo)
                with session([executable], repo, url, env) as mcp:
                    assert "CLI MCP smoke marker" in mcp.tool("list")
                    assert "CLI MCP smoke marker" in mcp.tool(
                        "recall", query="fixture request", includeSources=["fixture-site"])
            finally:
                server.shutdown()
                worker.join(timeout=5)


if __name__ == "__main__":
    smoke(sys.argv[1])
