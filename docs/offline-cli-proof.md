# Offline CLI proof

Run `scripts/offline-cli/run` on Linux with Docker and jq. The runner acquires the pinned npm packages while building the image. Each scenario runs as an unprivileged user with a disposable home and workspace, synthetic credentials, and an HTTP fixture on loopback. The runtime container has no external network, and the harness fails on attempts to reach an IP address or port outside the fixture. The fixture supplies model responses. The actual CLI runs the command, writes the file, produces the Result, persists the session, and handles cancellation.

| Provider | Tested and minimum proven version | Required Task contract |
| --- | --- | --- |
| Claude Code | 2.1.358 | Stream JSON initialization, Bash file write, Result via `StructuredOutput`, session resume in a new process, Task process tree termination |
| Codex | 0.180.0 | App Server initialization over stdio, `exec_command` file write, strict Result schema, thread resume in a new process, `turn/interrupt` and Task process tree termination |

CI accepts the exact versions above. Raising a pin requires rerunning both scenarios. The status cases verify each CLI reports Ants’ isolated home and sends zero prompts. Codex also reports a synthetic API-key login separately from a missing login. The proof uses one model identifier per fixture and makes no claim about supported production models. The Codex fixture disables background plugins, daemon updates, and startup update checks to keep the turn offline. Later adapters need their own permission and settings coverage.

## Optional capabilities

Each consuming Ticket must prove the native behavior or the Ants implementation before enabling the capability.

| Capability | Evidence from this proof | Required follow-up |
| --- | --- | --- |
| Approval routing | The fixture runs one pre-authorized tool action per provider. | Prove provider requests routed through Ants decisions or enforce Ants-owned approvals for every route. [#422](https://github.com/oyvij/ants/issues/422) |
| Scoped local tool relay | Both built-in commands wrote the intended file in the disposable workspace. | Prove equivalent scoped relay and enforcement for local tools, files, and commands. [#414](https://github.com/oyvij/ants/issues/414), [#444](https://github.com/oyvij/ants/issues/444) |
| Steering | A fresh process resumed each persisted conversation. Codex interrupted a turn. | Prove in-flight message delivery or an Ants stop-and-resume path with the same permissions. [#428](https://github.com/oyvij/ants/issues/428) |
| Skills | The core scenarios require zero Skills. | Prove isolated Skill selection or supply authorized material through Ants. [#426](https://github.com/oyvij/ants/issues/426) |
| Account and model metadata | Claude authentication status and Codex App Server account metadata work without inference. Settings fixtures cover subscription plans and invalid status. | Verify model and effort discovery separately. [#413](https://github.com/oyvij/ants/issues/413), [#448](https://github.com/oyvij/ants/issues/448) |
| Usage | Codex emitted token-usage notifications. Token and usage-limit semantics are unverified. | Prove total and current usage separately and report unavailable data explicitly. [#455](https://github.com/oyvij/ants/issues/455), [#460](https://github.com/oyvij/ants/issues/460) |
| Plan events | No plan tool is invoked. | Prove native plan events or supply Ants Checklists through its tool contract. [#446](https://github.com/oyvij/ants/issues/446) |

The restricted Assignment phase added by [#414](https://github.com/oyvij/ants/issues/414) checks the
model-facing tool list on both pinned CLIs. Claude offers only the Result schema tool. Codex confirms
tool isolation and offers zero tools. Both return the same typed output `{"file":"proof.txt"}` without
creating that file. A fresh downstream process receives the first Result's typed output as input.
The refusal phase asks for an unavailable command through the scripted model and
checks the CLI's refusal and the absence of a file effect. These scenarios use only the loopback model
fixture.

## Evidence and gates

The `offline-cli` job uploads sanitized JSON lines as `offline-cli-evidence-<attempt>`. It records versions, stream event kinds, checked Results and files, fixture request counts, history checks, and exit status. Raw requests, credentials, trace payloads, and CLI logs stay in the disposable container. Both real scenarios produced a `done` Result for `proof.txt`, including after resume. Claude exited with status 143 after Task cancellation. Codex reported an interrupted turn and its tool processes exited before App Server shut down with status 0.

The runner also verifies that each deliberately absent binary exits with a specific failure. The CI gate fixture rejects historical three-shard success, a partial dispatch, and skipped or failed proof. Existing required shard checks fail when the proof has not passed. Same-tree reuse and publishing require all four checks on the tested tree. The proof records the checked-out tree because a pull request can test a GitHub merge commit. A failed-job rerun replaces only the retried jobs' results. Beta and stable images build from the same commit as the gated release. The JUnit test PATH and opt-in live tests are configured separately.

Ticket [#415](https://github.com/oyvij/ants/issues/415) checks the original model and effort before
and after a custom Agent upgrade. The Ants Assignment fixture captures Claude launch flags and
Codex App Server requests. Both return the same typed Result after migration. A saved unsupported
effort produces a Task failure before any model turn. The pinned CLI fixtures independently
verify the matching model and effort on the loopback request.

| Pinned CLI | Request model and effort before and after | Result | Unavailable tool |
| --- | --- | --- | --- |
| Claude Code 2.1.358 | `claude-sonnet-5-5`, medium | `done`, file value `proof.txt` | Refused, with no file written |
| Codex 0.180.0 | `gpt-5.4`, low | `done`, file value `proof.txt` | Refused, with no file written |

Ticket [#421](https://github.com/oyvij/ants/issues/421) adds a read-only Assignment to
each pinned CLI proof. The loopback model requests a file read, name search, content search,
a linked read, a file creation and a shell write. Each CLI returns a typed Result after the
three permitted operations and the three refusals. The original file and linked destination
retain their contents, and the attempted creation leaves no file. The Ants Assignment harness
also tests the production relay on each adapter, including parent paths and protected files.

The controlled Assignment route grants Ants' read, name search and content search tools
within its Task directory. A parallel instance can select the shared Run directory as
its root. A selected tool or Limit outside this slice produces a Task notification. Ants
retains dormant rules and former sandbox settings for review and converts implicit access
at startup or import. During the staged rollout, an implicit Codex definition that
already lists Skills keeps its original integration for work that uses those Skills.
An Assignment that selects no Skills uses the isolated route.

Ticket [#444](https://github.com/oyvij/ants/issues/444) adds scoped document and Git tools to
isolated Assignments. Both adapters use the same Ants implementation. `Write` creates a
document and `Edit` replaces an existing document, each within its own Limit. Relative Limits
are anchored to the Task directory. A leading slash anchors a Limit to the shared Run directory. Document paths cannot enter clones, internal folders, protected locations or symbolic
links. The Git tool accepts permitted arguments to `log`, `diff`, `show` and `merge-base` against
a physical clone or Ants-managed worktree in the Task directory. A Protected Command prefix always takes precedence.
Git needs Bubblewrap with unprivileged namespaces and a compatible Git binary. The Task shows
a launch refusal if Ants cannot provide the sandbox. A worktree must belong to the corresponding Run clone and Task instance. Its inspection is limited to
its own HEAD and ancestors.

In the local loopback proof, Claude Code 2.1.358 and Codex 0.180.0 each used the compiled Ants
relay to create and edit documents in `scout/`, `tickets/`, `proposal/` and `walkthrough/`.
Both returned the expected outputs for all four Git operations, refused out-of-scope and
linked destinations, and left the clone unchanged. In a separate instance case both CLIs
wrote to the explicitly granted shared Run folders and inspected the current worktree while
refusing sibling-history queries. The Assignment parity tests exercise these operations
through Ants and cover the launch refusal on hosts without namespaces.
Lead can use its shipped document and Git permissions and published Your tools in an isolated
Assignment. It uses the staged Claude integration for existing Skill Tasks.
