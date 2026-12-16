# MCP — bring external MCP servers onto the bus

Each tool of an MCP server (stdio) you list becomes a capability `mcp.<server>.<tool>` that agents can
call. The servers are listed in `data/mcp.json`, in the usual MCP client shape:

```json
{"mcpServers": {"files": {"command": "npx",
  "args": ["-y", "@modelcontextprotocol/server-filesystem", "C:/notes"],
  "envFrom": ["SOME_TOKEN"], "tools": ["read_file"], "tags": ["notes"]}}}
```

Each server runs as a child process with a minimal environment: no kernel socket, no vault, only
the variables its entry names. Its capabilities are on no budget allow-list, so an agent with a
policy (the steward) needs the owner's approval to use one. A server that exits is unregistered and
restarted a few times.

| Capability | What it does |
|---|---|
| `system.mcp.status` | each server's state, its capabilities and the last error |

**Setup**: `data/mcp.json` (no file: no servers, only the status).

## Install

Ask Kiwi: *"install the mcp plugin from the registry"*. The `mk8-registry` tool fetches it from
[mk8.tools](https://mk8.tools/plugins/mcp), checks its sha256, and the plugin installer builds it
on an isolated kernel before it goes live.

## Source and tests

The source lives in the [MK8 repository](https://github.com/gazolla/MK8) under
`projects/Kiwi/system/mcp`; it is tested by the `McpTests` suite.
