"""Keep a single MCP client alive while Compose replaces its daemon."""
import os
from pathlib import Path
import subprocess
import sys
import time
from urllib.error import URLError
from urllib.request import urlopen

from mcp_smoke import session


cli, url, *compose = sys.argv[1:]
repo = Path(os.environ["PIERIA_SMOKE_ROOT"]) / "host-project"
with session([cli], repo, url) as mcp:
    assert "Persistent container smoke memory" in mcp.tool("list")
    subprocess.run([*compose, "up", "-d", "--force-recreate", "--no-deps", "daemon"], check=True, timeout=90)
    for _ in range(90):
        try:
            with urlopen(url + "/pieria-health", timeout=2):
                break
        except (OSError, URLError):
            time.sleep(1)
    else:
        raise RuntimeError("Daemon did not recover after replacement")
    assert "Persistent container smoke memory" in mcp.tool("list")
