# Each AI provider has its own model and effort

Implementation is tracked in [Spec #410](https://github.com/oyvij/ants/issues/410).

An Agent has a model and reasoning effort for each AI provider, and an Agent Task inherits or replaces each
pair independently. Claude Code's 12 levels and Codex's five gave the same number different meanings, so a
Provider override selects the saved pair for that AI provider without translating a level. A failed launch tells
us too little about the cause to justify another attempt or a more expensive model, so a failed Agent Task
waits for the user.

## Consequences

- Migration resolves the old level or pinned model using the original AI provider's rules. It supplies a
  default for the other AI provider on the Agent and leaves the Task to inherit that pair.
- A missing or retired choice is visible in Diagnostics. Neither refreshing the model list nor changing the
  Provider override silently replaces a saved model.
- An invalid Result or Story set still gets its specific correction in the same session. Usage limits still
  pause and resume. Continue and Start fresh remain available to the user.

The restricted Assignment rollout in [#414](https://github.com/oyvij/ants/issues/414) uses the existing
provider-specific launch choices and leaves failed restricted Tasks waiting for the user.
[#415](https://github.com/oyvij/ants/issues/415) adds both pairs to custom Agents, keeping the
preferred AI provider in `cli`. The legacy model and level fields remain available to the
legacy editor and retry policy. Deployed Task levels still take precedence during the transition.
External Agents resolve their pairs without a file write. Existing Agents keep their preferred
AI provider until provider switching has equivalent enforcement. Account model discovery follows
in [#448](https://github.com/oyvij/ants/issues/448), and
[#419](https://github.com/oyvij/ants/issues/419) owns the general failure policy.
