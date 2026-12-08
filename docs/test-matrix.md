# MS5 claim-to-test matrix

Every final claim in [specification.md](specification.md) is listed here with:
- the assumption it relies on;
- the exact test, or tests;
- the run that executed it;
- the evidence path, relative to the repository root;
- the observed result.

**Rules.**
- A claim is **Supported** only if a team-generated course-cluster (Hokea) run or the named local measurement passed on the MS5 release.
- A local pass alone is marked **Local only**.
- A claim we could not establish is marked **Open**.

The MS3 matrix, with its fault codes and per-test notes, is kept as [ms3-test-matrix.md](ms3-test-matrix.md).

**Runs referenced.** [results/ms5/README.md](../results/ms5/README.md) gives the exact labels, counts, image digests and commands.

| Run | What | Path |
|---|---|---|
| **LOCAL** | `make test` in the Linux harness container at the release candidate `6d2a506` | `results/ms5/local-make-test/` |
| **CORE** | `hokea test` of the `core` suite on the course cluster, namespace `team-06`, tests at `769aae6` (`6d2a506` changes only the benchmark and adds a unit test), public images built from `10e0d0e` | `results/ms5/hokea-core/` |
| **P99** | `hokea test` of the `benchmark` suite on the course cluster at `6d2a506`, same images | `results/ms5/hokea-p99/full/` |
| **MS3-T1** | Team 1 rechecks (tests at `769aae6`) against jars built from `6cf42a9`, the commit Team 1 tested | `results/ms5/local-ms3-6cf42a9/` |
| **LOAD** | The §4.5.5 lease-under-load measurement, local, ten runs | `results/ms5/lease-load-4.5.5/` |
| **JUNIT** | `mvn -B verify` (part of LOCAL) | the LOCAL log |

## Safety

| Claim | Assumptions | Tests | Runs | Result |
|---|---|---|---|---|
| **S1** success only from a live, started copy with verified outputs under its own prefix | Honest workers; store correct | `test_system.py::test_success_requires_published_correct_outputs`; `test_api.py::test_source_descriptors_are_verified_before_acceptance`; `SchedulerStateMachineTest.malformedOrForeignOutputDescriptorsAreRejectedAndAnEmptyOutputIsAccepted`; `ArtifactStoreTest.anEmptyOutputIsIntegrityValidAndVerifiedLikeAnyOther` | LOCAL, CORE (the Python tests) | **Supported**: the Python tests pass in LOCAL and CORE; the JUnit tests pass in LOCAL |
| **S1** expired and cancelled copies rejected, for SUCCESS and FAILURE | — | `test_ms5_team1.py::test_replays_return_saved_receipts_and_expired_reports_are_rejected_symmetrically`; `test_ms5_protocol.py::test_either_copy_wins_and_the_child_reads_its_bytes[*]`; `test_ms5_protocol.py::test_a_delayed_backup_start_after_the_original_won_is_rejected` | LOCAL, CORE | **Supported**: passes in LOCAL and CORE |
| **S2** assignment only after parents succeed; atomic child release; exact input binding; idempotent start | — | `test_system.py::test_join_and_independent_branch_concurrency`, `::test_functional_multiple_jobs_workers`; `test_functional_workload.py`; `test_ms5_team1.py::test_a_child_is_claimable_as_soon_as_its_parent_success_is_accepted`, `::test_a_repeated_start_returns_the_same_receipt_and_the_attempt_can_still_succeed` | LOCAL, CORE, MS3-T1 | **Supported**: passes in LOCAL and CORE, and the Team 1 cases also on the `6cf42a9` build (MS3-T1) |
| **S2** a child reads the **winner's** exact bytes after a race | — | `test_ms5_runtime.py::test_a_backup_beats_a_slowed_worker_and_the_loser_is_stopped`, `::test_the_original_wins_when_its_backup_is_slower_and_the_backup_is_stopped`; `test_ms5_protocol.py::test_either_copy_wins_and_the_child_reads_its_bytes[original\|backup]` | LOCAL, CORE | **Supported**: passes in LOCAL and CORE |
| **S3** at most two live copies, the second a marked backup on another session; one accepted success; one release; one job completion | — | `test_ms5_protocol.py::test_two_valid_reports_race_and_exactly_one_is_accepted`, `::test_either_copy_wins_and_the_child_reads_its_bytes[*]`; the runtime race tests; `check_history` on every exported history | LOCAL, CORE | **Supported**: passes in LOCAL and CORE |
| **S3** replays return saved receipts; a failure replay does not requeue again | — | `test_ms5_team1.py::test_replays_return_saved_receipts_and_expired_reports_are_rejected_symmetrically`; `test_system.py::test_duplicate_conflicting_stale_reports_and_retry` | LOCAL, CORE, MS3-T1 | **Supported**: passes in LOCAL and CORE, and the replay case also on the `6cf42a9` build (MS3-T1) |
| **S3** the checker rejects a third owner, an unmarked second owner, a backup on the same worker, two winners and a child using losing bytes, and still accepts MS3 histories | — | `tests/unit/test_history_checks.py` (31 tests, sample races in `tests/unit/ms5_sample_history/`) | LOCAL, CORE | **Supported**: passes in LOCAL and CORE. Every exported history also passes the offline checker: 72 local and 56 cluster evidence directories |
| **Fencing** the same task always returns with a higher attempt number, on all four requeue paths | — | `test_ms5_team1.py::test_the_same_task_always_gets_a_higher_attempt_number[failure-before-start\|failure-after-start\|expiry-before-start\|expiry-after-start]` | LOCAL, CORE, MS3-T1 | **Supported**: passes in LOCAL and CORE, and on the `6cf42a9` build (MS3-T1) |
| **Stop** a losing copy receives STOP on contact, interrupts its operation, kills child processes, sends no report and confirms | Worker reachable | `test_ms5_runtime.py` race tests (`assert_loser_stopped`); `test_ms5_protocol.py` (repeated STOP, late report and start rejected) | LOCAL, CORE | **Supported**: passes in LOCAL and CORE |

## Liveness and recovery

| Claim | Assumptions | Tests | Runs | Result |
|---|---|---|---|---|
| **L1** FIFO ready order; tie-break by task id | — | `test_ms5_team1.py::test_children_released_together_are_queued_in_task_id_order`, `::test_the_same_task_always_gets_a_higher_attempt_number` (control job) | LOCAL, CORE | **Supported**: passes in LOCAL and CORE |
| **L1** a slow worker that renews keeps its task | — | `test_lease_faults.py::test_slow_worker_with_heartbeats_keeps_its_task` | LOCAL, CORE | **Supported**: passes in LOCAL and CORE |
| **L1** worker-side operation timeout is a reported failure, not an expiry | — | `test_ms5_team1.py::test_a_worker_operation_timeout_is_a_reported_failure_not_a_lease_expiry` | LOCAL, CORE | **Supported**: passes in LOCAL and CORE |
| **L1** speculation: a slowed original triggers a backup on another worker; either copy may win | Idle worker available | `test_ms5_runtime.py::test_a_backup_beats_a_slowed_worker_and_the_loser_is_stopped`, `::test_the_original_wins_when_its_backup_is_slower_and_the_backup_is_stopped` | LOCAL, CORE | **Supported**: passes in LOCAL and CORE |
| **L2** a crashed worker's task is reassigned with a higher attempt | Idle worker available | `test_worker_crash.py::test_worker_crash_reassignment`; `test_crash_rerun_bounded.py::test_dead_worker_task_rerun_within_budget`; `test_lease_faults.py::test_crash_at_each_attempt_stage_is_recovered[*]`, `::test_restarted_worker_is_a_new_session_and_the_old_identity_stays_dead` | LOCAL, CORE | **Supported**: passes in LOCAL and CORE |
| **L2** a surviving copy keeps the task; no requeue while it lives | — | `test_ms5_runtime.py::test_a_backup_that_loses_its_lease_leaves_the_original_running_without_requeue` (pause locally, Pod deletion on the cluster) | LOCAL, CORE | **Supported**: passes in LOCAL and CORE. On the cluster the backup's Pod is deleted instead of paused, so the check that a resumed backup learns its lease is gone runs only in LOCAL |
| **L2** a permanent failure fails the job and cancels descendants; a retryable failure is retried and counted; the retry cap | — | `test_ms5_runtime.py::test_a_permanent_failure_fails_the_job_and_cancels_blocked_descendants`, `::test_a_retryable_failure_is_retried_and_counted`; `test_ms5_team1.py::test_a_worker_operation_timeout_is_a_reported_failure_not_a_lease_expiry`; `SpeculationTest` failure orders | LOCAL, CORE | **Supported**: passes in LOCAL and CORE (`SpeculationTest` in LOCAL) |
| **L2** pause, partition and message loss (native only: Kubernetes has no SIGSTOP or per-link proxy) | — | `test_lease_faults.py::test_paused_worker_loses_its_lease_and_its_late_work_is_rejected`; `test_network_faults.py` (7 tests including the chaos campaign) | LOCAL | **Local only**: all pass in LOCAL (`6d2a506`); Kubernetes cannot pause a Pod and the fault proxy is in-process |
| **P-REC** reassignment ≤ lease + 2 s after the last accepted renewal, scheduler timestamps | Idle worker polling; scheduler not paused | `test_ms5_runtime.py::test_crash_recovery_without_a_backup_still_requeues_after_the_lease`; `test_crash_rerun_bounded.py` | LOCAL, CORE | **Supported**: passes in LOCAL and CORE |

## Performance, storage and metrics

| Claim | Assumptions | Tests | Runs | Result |
|---|---|---|---|---|
| **P-TWIST** slow-fleet p99 ÷ healthy-fleet p99 ≤ 1.25 (10 workers, one at 5×) | Same workload, load, resources and settings in both fleets | `tests/benchmark/test_ms5_p99.py` (calibration, alternating fleets, scoring); `benchmarks/ms5_p99.py` | P99 | **Supported** (pooled, as the plan defines the criterion): 300 jobs per fleet, ratio **1.0040** ≤ 1.25. Per trial: 1.2852, 0.9927, 0.9994; trial 1 misses on its own (report §5.2 explains why). Calibration: the slowed worker ran 4.63× and kept renewing |
| **Metrics** a metrics request's work under the lock is bounded; a 5 s lease holds at Team 1's load | Local host; one trial per configuration | `LoadGen.java` and `run-arm.sh` (in the LOAD folder) | LOAD | **Local only** (off shared infrastructure, as the plan requires): 5 s lease, no expiries in 5 runs, worst gap 0.38 of the lease; metrics p99 29.3 ms → 23.1 ms |
| **Storage** capped store returns 507 and writes nothing; `DELETE` limited to `runs/`; non-accepted copies reclaimed | Private capped store | `ArtifactStoreTest.aFullStoreRefusesClearlyWritesNothingAndRecoversSpaceByDeletingAttemptObjects`; `SpeculationTest` reclaim cases | JUNIT | **Local only** (unit level; the store is not given a cap on the shared cluster) |
| **Memory** about 12 KB per task; a 256 MB scheduler heap holds 8,000 tasks | — | LOAD runs (`histogram.txt`, `rss.txt`) | LOAD | **Local only** |

## Not supported or not claimed

- Scheduler durability and failover, store recovery, and Byzantine workers: out of scope (specification §5).
- Exactly-once external side effects: not claimed.
- Pause, per-link message faults and partitions on Kubernetes: not run on the cluster. Kubernetes cannot pause a Pod, and the message proxy is in-process. They are covered by the native suite only.
