# A successful workflow can contain skipped jobs or only a dispatched subset.
.jobs as $jobs
| ["offline-cli", "test / test (look)", "test / test (browser)", "test / test (rest)"]
| all(.[]; . as $name | [$jobs[] | select(.name == $name) | .conclusion] == ["success"])
