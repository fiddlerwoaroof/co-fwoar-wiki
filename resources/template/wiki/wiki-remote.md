# wiki-remote

A small program that gives an agent running somewhere else — a cloud coding agent, a
container — the wiki's MCP tools, over Iroh. It was asked for so that the operator "should be
able to give a cloud agent docs about setting it up in their cloud environment and then it
can prompt [him] for a capability token somehow and get access to the wiki", over an Iroh
connection only, as something that "should basically wrap the MCP server: either just proxy it
or provide a CLI to invoke its tools" (the author's instruction). It does both.

It lives in `libs/wiki-remote`, a Rust program with its own `Cargo.lock` and flake, so that it
splits out as a repository of its own like the other libraries ([[command-reference]]). It is
not a command of `bin/wiki`: the place it runs has no JVM and no checkout.

## What it does

| Command | |
|---|---|
| `wiki-remote id` | this endpoint's id, its key made on first use |
| `wiki-remote server TICKET` | remember the server's ticket |
| `wiki-remote pair [CODE]` | pair with a code from `wiki pair --text` (argument, `WIKI_REMOTE_PAIR`, or standard input) |
| `wiki-remote status` | whether the server answers, and with which tools |
| `wiki-remote tools` | the server's tools and their arguments |
| `wiki-remote call TOOL [K=V …]` | one tool call; prints its text |
| `wiki-remote mcp` | a stdio MCP server: each JSON-RPC line read is sent to the wiki's `/mcp`, each answer written back |

It speaks the server's `moldable/http/1` ([[moldable-native]]): one HTTP/1.1 request on a
stream of its own. It asks for `/mcp` and, when pairing, `/api/pair`, and for nothing else. It
only dials out, and asks no router for a port mapping.

## How an agent is let in

The tool holds no token. Its key is an endpoint id, and the server gives a paired endpoint's
requests that endpoint's own capability ([[clojure-backend]]). So the "prompt for a
capability" is the agent showing its id and the operator pairing it:

1. the agent runs `wiki-remote id` and asks the operator to run
   `bin/wiki device add <id> --allow mcp,read,ask,embed --name "cloud agent"`;
2. the operator gives it the server's ticket, `bin/wiki device ticket` — an address, no
   credential;
3. `wiki-remote status` then lists the tools.

An agent that is to be a world of the frame harness is paired with `world` as well
(`--allow mcp,read,embed,world`). The tools then include a world's ten, `frame_instantiate`
to `frame_call`, `frame_judge` among them (ticket:ef514889) ([[command-reference]], frame-store-harness-for-llm-agents;
ticket:b4dbca50). A world ends only when the agent calls `frame_finish`: that runs the
frame's own checks and records the refinements its fills propose (ticket:4292063f). wiki-remote
lists whatever tools the server offers, so a new tool needs no change to it. Its reads are checked against its endpoint as every request of a device
is, under its token narrowed to the world.

Nothing secret passes through the conversation. An unpaired endpoint is told exactly that
command, with its id filled in. Two other ways exist for an environment that can hold
secrets: a pairing code as `WIKI_REMOTE_PAIR`, or a capability token as `WIKI_TOKEN`. The
operator ends an endpoint's access with `bin/wiki device remove <id>`.

The file an agent is given is `libs/wiki-remote/AGENT-SETUP.md`; the operator's side is in its
`README.md`.

## Limits

- It needs `wiki serve --iroh` running, which only the operator starts.
- **Run against a live server, read-only**: an agent elsewhere used it in read-only mode to read
  this wiki and write frame-store-harness-for-llm-agents (the author's instruction); its framing,
  parsing and arguments are tested, and it reads the ticket `bin/wiki device ticket` prints.
- It needs to reach Iroh's relays; an environment that allows only named hosts must allow
  them. Not yet tried from a cloud environment.
- Rust 1.91 or later to build.

## Sources

- [[facts#f9185601]] (this documentation came with the tool)
