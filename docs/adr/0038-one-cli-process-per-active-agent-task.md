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

## First rollout

Ticket [#414](https://github.com/oyvij/ants/issues/414) uses the BPMN property
`ants.restricted-assignment=true` for an Assignment on an Agent with `tools: []` and zero selected Skills
and Scripts. Codex also requires `sandbox: read-only`. Both CLIs get the shared Assignment, inputs and
Run Profile context, including the configured Vault, Source map and Answer History locations. They can
return a typed Result using the supplied text. Local file access, image inputs, Send and Task Stop are unavailable on
this route. Cancel the Run to end its process.

Claude keeps streaming. Codex starts a tool-isolated ephemeral thread over stdio. Ants can request a
Result correction in the same thread while the process is active. Continuing after that process exits
requires a durable isolation contract. The current action is Start fresh. Ants reads historical Transcripts
and keeps the exec route for existing Tasks outside this opt-in until the production cutover.

The owning Tickets cover native Skills [#426](https://github.com/oyvij/ants/issues/426), file and command
Limits [#444](https://github.com/oyvij/ants/issues/444), Send and Stop [#428](https://github.com/oyvij/ants/issues/428),
durable recovery [#432](https://github.com/oyvij/ants/issues/432), and production exec removal
[#469](https://github.com/oyvij/ants/issues/469).
