"""Send real MCP requests to a packaged CLI and bound startup, responses and shutdown."""
from contextlib import contextmanager
import json
import os
import queue
import subprocess
import threading


class Session:
    def __init__(self, process):
        self.process = process
        self.responses = queue.Queue()
        self.request_id = 0
        threading.Thread(target=self.read_output, daemon=True).start()

    def read_output(self):
        for line in self.process.stdout:
            self.responses.put(line)
        self.responses.put(None)

    def send(self, message):
        self.process.stdin.write(json.dumps({"jsonrpc": "2.0", **message}) + "\n")
        self.process.stdin.flush()

    def call(self, method, params=None):
        self.request_id += 1
        self.send({"id": self.request_id, "method": method, "params": params or {}})
        while True:
            raw = self.responses.get(timeout=45)
            assert raw is not None, f"MCP process exited during {method}"
            response = json.loads(raw)
            if response.get("id") == self.request_id:
                assert "error" not in response, response
                return response["result"]

    def tool(self, name, **arguments):
        result = self.call("tools/call", {"name": name, "arguments": arguments})
        assert not result.get("isError"), result
        return json.dumps(result["content"])


@contextmanager
def session(command, cwd, url, env=None):
    process = subprocess.Popen([*command, "mcp", "--daemon-url", url], cwd=cwd,
                               env=env or os.environ.copy(), text=True, encoding="utf-8",
                               stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    try:
        mcp = Session(process)
        initialized = mcp.call("initialize", {"protocolVersion": "2024-11-05", "capabilities": {},
                                             "clientInfo": {"name": "release-smoke", "version": "1"}})
        assert initialized["serverInfo"]["name"] == "pieria", initialized
        mcp.send({"method": "notifications/initialized"})
        tools = {tool["name"]: tool for tool in mcp.call("tools/list")["tools"]}
        assert {"recall", "remember", "list", "forget", "revise", "revisions"} == tools.keys(), tools
        assert "query" in tools["recall"]["inputSchema"]["required"], tools["recall"]
        yield mcp
        process.stdin.close()
        assert process.wait(timeout=15) == 0
    finally:
        if process.poll() is None:
            process.kill()
            process.wait(timeout=10)
