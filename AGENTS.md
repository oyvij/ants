# Ants

Runs BPMN Processes whose Tasks are AI agents.

- Testing: while building, run only what the change touches, locally: `scripts/affected-tests --run` (seconds to a
  minute). Before pushing, run its classes, or the whole local suite (`./gradlew test -Pshard=rest`) when it says so.
  An Agent Task in an Ants Run doesn't run the whole local suite unless it has to.
  The browser shards (BrowserTest, LookTest, …) run locally too, once Chromium is installed
  (`./gradlew playwright --args="install chromium"`), and the user won't run them for you: for a change to the
  pages, run the affected browser tests locally (`./gradlew test -Pshard=browser`, `-Pshard=look`). Pushes to a branch start
  no CI; the full suite runs on the pull request and on main, and gates the merge and the release. A red job that
  is a flake reruns alone (`gh run rerun <id> --failed`), and the flaky test gets a fix of its own. Before handing
  tickets to parallel agents, run `gh workflow run soak.yml` (the suite five times at once, under CPU load, in random
  order) and fix any test it finds flaky. Main must never go red after a merge. Before merging a PR or
  reporting a spec done, bring the branch up to date with its target and run the full suite on CI on that tip
  (`gh workflow run ci.yml --ref <branch>`), fix every failure and rerun until all shards are green. A green run
  from before the last merge doesn't count.
- A spec is a GitHub issue, and its Tickets are its sub-issues. The first one, "Spec: Ants v1" (#27), lived in
  `docs/spec.md` until it was deleted; #27 links its last version.
- Helper scripts live in `scripts/` (each prints its usage with `--help`); project skills in `.claude/skills/`.

## Implementing a spec across Tickets

For every implementation of a spec with multiple Tickets, including work started with Matt Pocock's
`implement` skill, use this workflow:

1. Create or reuse `spec/<spec-number>` as the integration branch. Start a new integration branch from
   current `origin/main`.
2. Use the spec's native GitHub dependencies to choose a Ticket. Read its context with
   `scripts/ticket-context <ticket-number>`. Start `ticket/<ticket-number>` from the integration branch
   after the Ticket's blockers are resolved and their changes are integrated.
3. Open a regular Ticket PR with `spec/<spec-number>` as its base. Link the Ticket and spec, record the
   acceptance evidence in the PR, and run the affected local tests. Bring in the current integration
   branch and require review and green full CI on the Ticket PR before squash-merging it there. Record
   the result on the Ticket and close it after that merge so dependent Tickets can start.
4. After all Tickets are integrated, open or update the spec PR from `spec/<spec-number>` to `main`.
   Merge the latest `origin/main` into the integration branch and run the full CI workflow on that exact
   tip before merging. This single PR is the path to `main` for the spec. Close the spec
   after it merges.

## Agent skills

### Issue tracker

Use GitHub Issues on `oyvij/ants` via `gh` for specs and Tickets. See `docs/agents/issue-tracker.md`.

### Triage labels

Use Matt Pocock’s five default GitHub labels. See `docs/agents/triage-labels.md`.

### Domain docs

Ants is a single-context repo with `GLOSSARY.md` and `docs/adr/`. See `docs/agents/domain.md`.
