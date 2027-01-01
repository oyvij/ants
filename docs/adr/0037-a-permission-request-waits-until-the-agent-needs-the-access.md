# An Agent asks for permission only when it needs the access

Implementation is tracked in [Spec #410](https://github.com/oyvij/ants/issues/410).

ADR 0029 interrupts a Task at the first refusal the user could resolve. That can leave an unattended Run
waiting for hours when the Agent could have finished with its existing permissions. The Agent must try a
permitted alternative where possible and explain the remaining need before Ants interrupts the user.

## Consequences

- The Agent explains its goal, the alternatives it considered and what it cannot finish if the user refuses.
  Ants supplies the actual operation, target and proposed Limit. A permanent denial never asks the user.
- A refusal stands for the rest of the Task, including resumed sessions. The Agent can continue with
  permitted work or end stuck. A refused operation stays forbidden through every tool.
- Always allow remembers a folder by its place in the Run workspace, the instance, a repo or the Vault.
  For example, a parallel Task can reach the Run's shared `scout/findings/` through a link. Saving that
  Run's absolute path would ask the user again in the next Run. Widening it to the parent would also
  grant access to unrelated files.
- Both AI providers must enforce the same Limits. If the CLI alone cannot enforce a Limit, Ants must
  enforce it or refuse the affected launch and explain why in Diagnostics.

The restricted Assignment rollout in [#414](https://github.com/oyvij/ants/issues/414) refuses configured
tools and Limits before inference. Ants treats an unexpected approval request from App Server as a
Task failure. [#422](https://github.com/oyvij/ants/issues/422) owns permission request routing.
