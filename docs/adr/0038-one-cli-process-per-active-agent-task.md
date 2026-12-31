# Each active Agent Task has its own CLI process

Implementation is tracked in [Spec #410](https://github.com/oyvij/ants/issues/410).

Ants will use Codex App Server over standard input and output for Codex once its required capabilities are
verified, and keep Claude Code's streaming CLI. Each active Agent Task gets its own process so working
folders, tools, cancellation and session state stay separate. In a local test with 20 simultaneous first
requests, 20 App Server processes used about the same memory as 20 Codex exec processes.

## Consequences

- One shared implementation owns Task behavior. Each AI provider's integration translates requests and
  events, including session resume. A session can outlive the process that ran it.
- Ants starts CLI processes when work needs them and releases them when the Task waits for the user or
  a Usage limit. Queued Tasks consume no CLI process.
- The comparison used Codex CLI 0.180.0 on Linux with a local test endpoint. It measured startup and
  memory at the first request. Long sessions, Subagents, builds and tests add their own resource use.
