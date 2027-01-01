# A Run keeps its AI provider choices

Implementation is tracked in [Spec #410](https://github.com/oyvij/ants/issues/410).

Changing the Provider override in Settings applies to new Runs, including the next start of a Schedule, and
leaves saved choices intact. A Run keeps the AI provider, model and effort it started with for each Agent Task,
even for Tasks it has yet to reach, because a later change could otherwise send work to a different AI provider
without the user's knowledge.
Each session belongs to one AI provider for its lifetime, including when Ants resumes it after a restart.

## Consequences

- The override in Settings wins, followed by the first override along the chain of Processes calling one
  another, the Agent Task's choice and finally the Agent's. Mixed leaves the choice to the next one.
- A Subagent and a So far summary use their Task's AI provider. Otherwise, even an all-Codex Run could
  send part of its Transcript to Claude Code for a summary.
- Switching back to Mixed restores the saved choices for new Runs. The user can switch as often as they like
  without editing a Process, Agent or Schedule.
- A lost login or a Usage limit cannot move work to a different AI provider. An unavailable AI provider can
  therefore hold up an existing Run even when the other one is available.
- A permission the user grants during the Run takes effect within its chosen scope. Keeping the model and
  effort does not freeze the user's permission decisions.
- A new editor session follows the current Settings choice. A dialog that resumes its session keeps its original
  AI provider.

Ticket [#414](https://github.com/oyvij/ants/issues/414) binds saved session ids to their Task instance, AI
provider and adapter. Codex So far stays unavailable until its own helper lands in
[#434](https://github.com/oyvij/ants/issues/434). The frozen Run plan is tracked in
[#417](https://github.com/oyvij/ants/issues/417).
