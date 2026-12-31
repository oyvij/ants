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
