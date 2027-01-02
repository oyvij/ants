# Ants

Runs Processes drawn in BPMN, where each Task is an AI agent doing one job, while the user is away.

This file is the glossary and nothing else.

The AI provider configuration, permission and resource terms below describe the planned behavior
in [Spec #410](https://github.com/oyvij/ants/issues/410).

## Language

### Defining work

**Process**:
A BPMN diagram defining how agents and the user get one kind of job done, from a starting input to a
report.
_Avoid_: workflow (Varde's word for a folder of Skills run in order), pipeline, flow

**Path**:
One route through a Process, picked from a dropdown on its start form: Build and ship's Human in the loop,
Answered as me, Take the recommendations, Hands-off until review and Feeling lucky. A Path differs in who answers
the Rounds and where the Run first waits on the user.
_Avoid_: mode, variant, flavour

**Task**:
One step of a Process, reading the inputs it names and ending in a result the next steps read.
_Avoid_: job, step, activity

**Agent Task**:
A Task an Agent carries out from its Assignment, or from the one Skill the Task names when it has no
Assignment, using the Skills the Task allows. For each **AI provider** it inherits the **Agent**'s model
and reasoning effort together or specifies its own pair.
_Avoid_: AI task, service task

**Assignment**:
What an Agent Task asks its Agent to do: the job, what to read and what to hand back.
A restricted Assignment hands back a typed **Result**. Its **Agent** can grant read and search
access to Task and shared Run files, document creation and editing within specific **Limits**
anchored to either directory, and read-only Git commands in a Task clone.
_Avoid_: instruction, prompt, brief, task description

**User Task**:
A Task the user carries out on a page, such as answering a Round or approving.
_Avoid_: human task, manual step

**Built-in Task**:
A Task Ants carries out itself, with no Agent and no user, such as cloning repos.
_Avoid_: system task, service task, Ants task

**Notify**:
A Built-in Task that adds its one line, filled in with `${…}`, as a **Notice** and lets the Run go on at once; it
never fails.
_Avoid_: alert task, message task

**Script Task**:
A Task that runs one Script from the library in the Run workspace, with no Agent, and hands its exit code, output
and payload to the Tasks after it; a Script that fails fails the Task like a failed Built-in Task.
_Avoid_: code task, script step

**Check**:
One thing **Publish** refuses in a Process, such as an element Ants doesn't run, naming the
element; a warning is a Check that doesn't refuse.
_Avoid_: lint, validation error, rule

**AI provider**:
Claude Code or Codex, chosen to carry out an **Agent Task**, help the user in an editor or write a progress summary.
Each session stays with one AI provider, even when a **Run** uses both.
_Avoid_: vendor, model, provider (on its own, easily confused with **Secret Provider**)

**Provider override**:
A choice of one **AI provider** for a **Process** and every Process it calls, or for all **Processes** and
editor helpers in Settings. An override in Settings takes precedence, and both preserve the choices underneath.
_Avoid_: fallback, default provider

**Mixed**:
The choice that lifts the **Provider override** where it is selected, in Settings or on a **Process**.
A **Run** in Mixed can use one **AI provider** or both.
_Avoid_: automatic fallback, load balancing

**Diagnostics**:
The list in Settings of configuration problems across Ants, what each one affects and where to fix it.
_Avoid_: error log, Pre-Run check

**Agent**:
A reusable definition of who does a **Task**, with a preferred **AI provider**, a model and reasoning effort for
each **AI provider**, standing instructions, tools and **Skills**. An **Agent Task** can choose a different
**AI provider** for the same Agent.
Ants ships four, split by what they may touch and whose voice they speak in, never by
job, which is the Task's: lead, engineer, proxy and librarian. A shipped Agent's Skills are its shipped ones plus
**Your Skills**, and its tools its shipped ones plus **Your tools**.
_Avoid_: worker, bot, ant

**Skill**:
A `SKILL.md` saying how to do one kind of job, which an Agent picks up on its own when its Task calls
for it; it knows nothing of Runs or Tasks.
_Avoid_: prompt, task instructions, Assignment

**Reference**:
A Markdown file beside a Skill's `SKILL.md`, in its folder or a subfolder, that the Skill points the Agent to; named
by its path relative to the Skill's folder.
_Avoid_: reference file, attachment, sub-skill

**Your Skills**:
The Skills the user adds to a shipped Agent, kept apart from its shipped agent file so an update to Ants keeps
them; Skills only, never tools, published like any Agent.
_Avoid_: custom Skills, extra Skills, Agent overrides

**Limit**:
A restriction on what an **Agent** may use a tool for, such as the folders it can write in or the commands
it can run. A folder Limit includes its subfolders by default and applies with either **AI provider**.
_Avoid_: Usage limit, sandbox setting

**Your tools**:
The tools the user adds to a shipped Agent, kept apart from its shipped agent file so an update to Ants keeps them;
they only add to its shipped tools, never past a deny rule Ants adds, and are published with Your Skills.
_Avoid_: custom tools, extra permissions, Agent overrides

**Script**:
A piece of JavaScript the user writes once and keeps in a library, with its inputs, vars and Secrets, that a Script
Task or an Agent runs the same way every time; an Agent that calls it gets its output, never its source or its
Secrets.
_Avoid_: Protected Command, Skill, snippet, macro

**Draft**:
The version of a Process, Agent, Skill or Script the user is still working on, which its editor keeps on the server
as they type, whatever state it is in. A Draft is never used: Runs, launches and Script Tasks use the published
version, and an item that is a Draft only can't be used at all.
_Avoid_: unsaved changes, work in progress, autosave

**Publish**:
Checking a Draft as Save and deploy and Save did and, when it passes, making it the published version, the one Ants
uses, and removing the Draft. A refused Publish keeps the Draft.
_Avoid_: save, deploy, release

**Setup**:
One file holding what the user made in Ants, without its history, which **Export** writes and **Import** reads,
to move it to another Ants or share it with someone else's.
_Avoid_: Ants state, backup, bundle

**Template**:
A named piece of a Process, kept in a library, that is copied into another Process and changed there;
editing a Template never changes the Processes it was copied into.
_Avoid_: pattern, snippet, fragment

**Schedule**:
A filled-in start form set to start a Run at given times, such as every hour, instead of once now; each of its
Runs starts with exactly what was filled in. A Process can have any number, each with its own values.
_Avoid_: cron, timer, trigger, preset

### Running work

**Run**:
One execution of a Process, including any Processes it calls, from its starting input to its end;
many Runs of one Process may be live at once. Every Run has a name, given on the start form or else its
Process and start time ("Build and ship, 12 Oct 21:40"), which the user can change; Ants shows it wherever the
Run shows, and its id, the engine's UUID, only small on the Run page.
_Avoid_: instance, job, execution

**Pre-Run check**:
What the Process page runs before **Start**: the Checks again, plus the settings, logins, CLIs and
remotes a Run needs. It shows **Ready** or **Can't start** with every reason, and a Run never starts
while it has one.
_Avoid_: preflight, validation

**Run workspace**:
The folder a Run works in, holding its clones and intermediate files, deleted when the Run ends, or kept
until the user dismisses it if the Run failed. Named after the Run as it started, `runs/<slug>-<uuid>/`. When the
Run's Profile has instructions, it holds their copy as `AGENTS.md` and `CLAUDE.md`.
_Avoid_: sandbox, scratch dir

**Run log**:
What the user and the answerers told a Run's Tasks, in order: every Round, every instruction to a stuck Task and
every message sent into a session; kept in the Run workspace.
_Avoid_: history, audit log, journal

**Source map**:
A list, configured in Ants, giving each repo a short name and saying where it lives, so Processes
and Tasks can name repos by that name.
_Avoid_: repo list, registry

**Vault**:
The user's store of knowledge Notes, kept across Runs and shared with Varde; only a Task whose Vault toggle
is on is told where it is.
_Avoid_: knowledge base, wiki, memory

**Profile**:
A named pair of one Vault and one Source map, such as `work` and `private`, one of them the default. A Process
can name its Profile and the start form picks the Run's; the Run then uses that Vault and Source map alone,
whether or not its repos are picked. It may also have Profile instructions.
_Avoid_: group, context, account

**Profile instructions**:
A Profile's standing instructions for every Agent in its Runs, the plain markdown file `profiles/<profile>/AGENTS.md`
in ANTS_HOME, edited on the Settings page; a missing or blank file means none. Each Run gets a copy at its start, and
they rank below a Task's Assignment, an Agent's and a Skill's own instructions and a repo's own CLAUDE.md or
AGENTS.md.
_Avoid_: user CLAUDE.md, global instructions, system prompt

**Verbosity**:
How much an Agent writes for the user to read: brief, normal or detailed. It changes wording and explanation only,
never content. Each Profile has a default; a Run keeps its own.
_Avoid_: tone, style, detail level

**Secret**:
A value the user gives Ants, such as a registry token, under one or more variable names, that Protected Commands
and Scripts use and Agents never see. Its value is either kept in the Safe or a Lookup.
_Avoid_: credential, env var, key

**Safe**:
Ants' one encrypted store of every Secret's value, opened by a Safe key the user is shown once and that Ants holds
only while the Safe is unlocked.
_Avoid_: vault, keystore, secret store

**Lookup**:
A Secret whose value lives in the user's own password manager, written as a pointer such as `op://Dev/npm/token`
that a Secret Provider resolves each time the Secret is used.
_Avoid_: reference, external secret

**Secret Provider**:
The command, such as `op read`, that resolves the Lookups of one scheme, run with the Secrets it needs to log in.
_Avoid_: vault provider, resolver, backend

**Protected Command**:
A command prefix, such as `yarn` or `mvn deploy`, that an Agent whose tools list `ProtectedCommand` may ask Ants to
run with any arguments, in its Run workspace, with the Secrets linked to it; the Agent gets its output, never the
Secrets. `ProtectedCommand(yarn)` limits it to that one.
_Avoid_: build, command, script

**Process Builder**:
The AI in the modeler that builds and changes the open Process from what the user writes to it, in a
continuous dialog; it does no Task, so it is not an Agent, and it never deploys or starts a Run.
_Avoid_: ProcessBuilderAgent, modeler chat, assistant

**Template Builder**:
The AI in the modeler that builds and changes the user's own open Template from what the user writes to it, with the
Process Builder's tools; its edits stay unsaved until **Save**, and it never opens on a shipped Template.
_Avoid_: Process Builder on a Template, template chat

**Build log**:
What the Process Builder keeps of a Process, or the Template Builder of a Template, it has worked on: what it is
for, the decisions taken and what is left, read by the next dialog about that Process or Template to carry on.
_Avoid_: chat history, session log, Transcript

**Result**:
What an Agent hands back when its Task ends: either done, carrying what the Task promised, or stuck,
saying what it needs from the user.
_Avoid_: response, return value

**Transcript**:
Everything an Agent Task's Agent said and did across all its launches, readable while it works and
after the Run ends.
_Avoid_: log, session, output

**Checklist**:
The steps an Agent sets itself while it works a Task, each ticked off as it goes.
_Avoid_: task list, tasks, plan

**Subagent**:
A helper an **Agent** starts within its session to carry out part of a **Task**. It uses the same **AI provider**
and can do only what both it and the Agent may do. A Subagent is never drawn in a Process.
_Avoid_: agent, child agent, sub-task

**Usage limit**:
How much an **AI provider**'s login may use in a window. An **Agent Task** that reaches it pauses, without the
user, and resumes after the reset.
_Avoid_: rate limit, quota

**Execution slot**:
Room for one active **Agent Task** across all **Runs** and both **AI providers**. A queued Task or one
waiting for the user, a login or a **Usage limit** reset holds no slot.
_Avoid_: thread, process

**Memory guard**:
The setting that delays new AI processes when available memory is below the reserve. Existing processes
continue, and queued work can start again when enough memory is available.
_Avoid_: memory cap, Usage limit

**Round**:
One set of questions a Task asks at once, answered together by the user, an Agent or the
recommendations, after which the Task resumes its session with the answers.
_Avoid_: batch, questionnaire, YOLO

**Permission request**:
An **Agent**'s request for access the user can grant when it cannot complete its **Assignment** with its
current permissions. **Always allow** adds a **Limit** to the **Agent** for both **AI providers** (to **Your tools**
on a shipped Agent), **Allow for this Task** applies only to that **Task**, and **Don't allow** refuses the
request for the rest of that Task.
_Avoid_: approval, prompt, permission prompt

**Answer History**:
Every question the user answered themselves, with their answer, kept across Runs and Processes so an
Agent can answer a Round the way the user would.
_Avoid_: answer log, memory

**Spec**:
What a Run is to build, written by an Agent and approved by the user where the Process draws an
approval; it holds the Run's Tickets and outlives the Run.
_Avoid_: PRD, plan, epic

**Ticket**:
One slice of a Spec, implemented by one Agent Task, with its status, its acceptance criteria and the
Tickets that block it; Agents move it along as they work, and the user can read and edit it.
_Avoid_: issue, story, card, task

**Story set**:
A guided reading of what a Run changed across its repos: stories that follow the code in the order it
runs, written for one review and never updated.
_Avoid_: tour, walkthrough

**Report**:
What a Run leaves behind once its Run workspace is gone: what was done and which repos it changed.
_Avoid_: summary, log

**Notification list**:
The one list of everything waiting on the user: a Task of any Run, such as a Round or a **Permission
request**, a scheduled Run that couldn't start, or a **Notice**; each entry leads to it.
_Avoid_: inbox, alerts

**Notice**:
A one-line entry on the Notification list that a Run left for the user to read; nothing waits on it, and it stays,
kept by Ants, until the user dismisses it.
_Avoid_: message, notification, alert

**Alert**:
What Ants sends to each phone or browser the user turned Alerts on for when a new entry arrives on the
**Notification list**; tapping it opens that entry. Sent by Web Push, with no outside account.
_Avoid_: push, push notification (**Push** is the Built-in Task that pushes repos)

### Showing work

**Dashboard**:
A named grid of Widgets the user arranges and Runs Post to; every change to it is kept as it is made, with no
Draft or Publish.
_Avoid_: board, panel, report

**Widget**:
One tile on a Dashboard, whose type fixes the data it accepts; its title can change, its id never does.
_Avoid_: tile, card, panel

**Post**:
Data a Run sends to one Widget, which the Widget adds to what it holds or puts in its place, as its type says;
it remembers the Run and Task that sent it.
_Avoid_: publish, push, update
