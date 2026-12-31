# Use each required job's newest result. Rerunning a failed shard keeps other jobs' prior results.
[.[].jobs[]] | group_by(.name)
| map(group_by(.run_attempt) | last)
| flatten as $jobs
| (["offline-cli", "test / test (look)", "test / test (browser)", "test / test (rest)"]
   | all(.[]; . as $name | [$jobs[] | select(.name == $name) | .conclusion] == ["success"]))
  and any($jobs[] | select(.name == "offline-cli") | .steps[]?;
          .name == "Prove both real CLIs (tree \($tree))" and .conclusion == "success")
