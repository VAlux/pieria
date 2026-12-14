# MCP tools

The gateway module supplies the stdio server and annotated memory tool handlers used by `pieria mcp`. The host CLI resolves the profile from `PIERIA_PROFILE` or the working directory and forwards tool calls to `PIERIA_DAEMON_URL`, which defaults to `http://127.0.0.1:8077`.

Run `pieria harness install claude-code`, `pieria harness install codex`, or `pieria harness install opencode` to register the server and lifecycle hooks. For a manual stdio registration, use the installed CLI as the executable and `mcp` as its first argument.

The gateway tests exercise the tool handlers against a loopback HTTP stub. The release smoke test also exercises MCP initialization, tool calls and profile selection through the native CLI.
