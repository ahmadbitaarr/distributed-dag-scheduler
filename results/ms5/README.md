# MS5 evidence

Every MS5 run we cite, with its exact source, images, command, label and result. Paths are relative to this folder.

## Images (course cluster)

Built from the service code at `10e0d0e`; later commits change only tests, the Hokea packaging and documents. Public on GitHub Container Registry and always referenced by digest:

| Role | Image |
|---|---|
| scheduler | `ghcr.io/hasanlm23123/dag-scheduler@sha256:9e7e5e8001497ecf8da89cf75f2f39bc02a7940af67b2ab8e1c95bf3445671b3` |
| artifact store | `ghcr.io/hasanlm23123/dag-artifact-store@sha256:d5e7071328046dbb80cef2d23c79fefb0048b6cae3a34f4cb2b31f3e7e04d53c` |
| worker | `ghcr.io/hasanlm23123/dag-worker@sha256:9d6fdf8737f8e966abef7552ecef046766de45f1b1f7ae5f3fa40451361aded9` |

- **Source.** The images carry the label `org.opencontainers.image.revision=10e0d0e27a3e9fc0dba6b2ffd509b218b991c180`.
- **Heap.** The scheduler image runs with `-Xmx256m` (`scheduler/Dockerfile`), and the Hokea adapter does not override it.
- **What ran.** Hokea's per-test metadata records the image each Pod actually ran. In all 56 `hokea-core` tests, these are exactly the three digests above.
- **Configuration.** `images.txt` has each image's entrypoint, environment and image ID.

## Runs

All times are UTC on December 8, 2026. The cluster commands are in each folder's `command.txt` and `images-and-revision.txt`. The packaging command is `python3 deploy/hokea/package_runner.py --suite <suite> --out <dir> --source-revision <rev> --scheduler-image … --artifact-store-image … --worker-image …`, then `hokea test --namespace team-06 -v -rA` from `<dir>`.

| Run | Where | Revision | Label | When | Result |
|---|---|---|---|---|---|
| **LOCAL** `make test` | Harness container, this laptop | `6d2a506` | `make-test-6d2a506-20261208T063421Z` | 06:34 | JUnit 109 passed; pytest **142 passed**, 2 skipped (need the course `hokea` package), 0 failed; all 72 histories pass the offline checker |
| **CORE** `core` suite | Course cluster, `team-06` | `769aae6` | `acceptance-hokea-20261208T052824-9061f796` | 05:28–05:46 | **87 passed**; all 56 histories pass the offline checker |
| CORE, first attempt | Course cluster | `277626c` | `acceptance-hokea-20261208T050719-8d5a6c31` | 05:07–05:24 | 70 passed, 2 failed, 15 errors (causes and fixes under `hokea-core/` below) |
| **P99** pilot | Course cluster (shared with the CORE run) | `769aae6` | `acceptance-hokea-20261208T052824-7b571bd0` | 05:28–05:35 | 4 passed; 20 jobs, 1 trial, ratio 1.0187 |
| P99, first full run | Course cluster | `769aae6` | `acceptance-hokea-20261208T054633-1a5ebd7e` | 05:46–06:18 | 8 passed; evidence lost in copy-out |
| **P99** full run | Course cluster (no other run of ours) | `6d2a506` | `acceptance-hokea-20261208T062704-b9c7baea` | 06:27–06:59 | **8 passed**; pooled p99 ratio **1.0040** (PASS); per trial 1.2852, 0.9927, 0.9994; calibration 4.63× |
| **MS3-T1** Team 1 rechecks | Native processes, WSL | tests `769aae6`, jars `6cf42a9` | `ms3-6cf42a9-team1-20261208T005835` | Dec 8, 05:58 | 7 passed |
| **LOAD** §4.5.5 | Native processes, WSL | `6cf42a9` vs `e71187b` | ten runs, `lease-load-4.5.5/runs/` | Dec 7 | see `lease-load-4.5.5/README.md` |

## Folders

### `local-make-test/`
- `make-test.log`: the full pytest output; `mvn-verify.log`: the verbose Maven run that gives the JUnit count.
- `command.txt`: source, image and command.
- `make-test-6d2a506-20261208T063421Z/<test>/`: one folder per service-backed test, with `events.jsonl`, `snapshots.json`, `metrics.json`, `manifests.json`, worker logs, `scheduler-health.json` (effective settings) and `metadata.json`. The `runtime/` scratch folders were left out.

### `hokea-core/`
- `launcher.log`: the Hokea launcher output, including pytest's own (`-v -rA`); `exit-status.txt`, `started-utc.txt`, `finished-utc.txt`.
- `images-and-revision.txt`, `package-report.json`: the source revision, the image digests and the runner environment. `package/` holds the exact files shipped to the runner (`payload.json` carries every test file byte for byte with its SHA-256).
- `pods-before.txt`, `pods-after.txt`: the `team-06` Pods before and after (none left behind).
- `runs/acceptance-hokea-20261208T052824-9061f796/<test>/`: per-test evidence as locally, plus `hokea/` (Hokea's metadata, observed Pod identities and image IDs, fault timeline). The `runtime/` scratch folders were left out.
- `first-attempt-277626c/`: our first cluster run, kept as a record. It got 70 passed, 2 failed, 15 errors, for two reasons, both fixed in `769aae6`:
  - The package left out the MS3 sample history that the checker unit tests read, which caused the 15 errors and one failure. The packaging unit test now runs those tests from the unpacked package.
  - `test_a_child_is_claimable_as_soon_as_its_parent_success_is_accepted` timed from the start of the report command rather than from the acceptance. Its `child-release.json` shows 59 ms before acceptance and the child READY 0.17 ms after it.

  Its launcher log and those two tests' evidence (plus the backup race from that run) are kept.

### `hokea-p99/`
- `full/`: the measured run (3 paired trials, 100 measured jobs per fleet, `6d2a506`).
  - **Results.** `runs/<label>/p99-score.md` and `p99-score.json` hold the score. Each fleet's folder holds `p99-fleet.json`: every job's acceptance and completion times, per-worker statistics, the scheduler's counters and the deployed settings. The calibration is in `test_calibration_slowed_worker_runs_5x_and_keeps_renewing/p99-calibration.json`.
  - **Pytest output.** `launcher.log` includes it; with `-rA`, each fleet's `P99-FLEET` line (with every measured job time) and the `P99-SCORE` line are printed there too.
  - **Compaction.** The run compacted its own evidence before copy-out (`benchmarks/ms5_p99.py: compact`, listed in `compacted.json`):
    - Hokea's `.raw` event files were removed only after checking they were byte-identical to our logs.
    - `runtime/` scratch was removed.
    - `worker-*.jsonl` and `scheduler.jsonl` were gzipped (`.jsonl.gz`), with each original's size and SHA-256 recorded.
    - `events.jsonl`, the snapshots, manifests and metrics stay plain. Gunzip the worker logs to run the checker's worker-side checks.
- `pilot/`: the 20-job, one-trial pilot at `769aae6`, compacted the same way after copy-out.
- `first-full-run-769aae6/`: the launcher log of the first full run. All 8 tests passed, so its pooled ratio was at most 1.25 (the scoring test asserts it), but Hokea's copy-out of its uncompacted evidence failed with `unexpected EOF`, and its numbers were lost. That failure is why the benchmark now compacts and prints its results.

### `local-ms3-6cf42a9/`
- Team 1's attempt-number, start-replay, child-release and receipt findings, rechecked against the scheduler and store jars built from `6cf42a9`, the commit Team 1 tested.
- The tests are `tests/integration/test_ms5_team1.py` at `769aae6`; the failure reports use the MS3 wire shape.
- `build-and-command.txt` has the jar SHA-256 sums and the command; `pytest.log` the output.

### `lease-load-4.5.5/`
The §4.5.5 lease-under-load measurement (local, ten runs). Its own `README.md` has the setup, table and findings.

## Checking the evidence again

Without starting any service (standard-library Python only):

```bash
python3 -m tests.harness.check_evidence results/ms5/local-make-test/make-test-6d2a506-20261208T063421Z/*/
python3 -m tests.harness.check_evidence results/ms5/hokea-core/runs/*/*/
python3 -m tests.harness.race_trace results/ms5/hokea-core/runs/*/test_a_backup_beats_a_slowed_worker_and_the_loser_is_stopped
python3 -m benchmarks.ms5_p99 results/ms5/hokea-p99/full/runs/<label>
```
