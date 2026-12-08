# MS5 response to Team 1's red-team report

Team 1 (Rishi Chawla, Anusha Kuruganty, Abby Sharrett, Thomas Wheeler) red-teamed our MS3 system at commit `6cf42a9`. This document answers every section of their report in order. For each finding it gives what Team 1 observed, what we did in MS5 or why the behavior is intended, and where the evidence is.

**Status values.**
- **Fixed**: MS5 changes the behavior.
- **Specified**: the behavior was already correct but undocumented. [specification.md](specification.md) now states it and a test pins it.
- **Not reproduced**: our test of the same property, on Team 1's commit and on MS5, does not show the reported behavior. We explain the likely cause.
- **Agreed**: Team 1 confirmed the property holds. We kept their check.
- **Limitation**: true and out of scope. It is documented in the specification and the report.

**Where the evidence is.**
- **Tests**: test names are `file::function`.
- **Cluster runs** (course cluster, `team-06`): `results/ms5/hokea-core/`.
- **Local container suite** (`make test`): `results/ms5/local-make-test/`.
- **The MS3 build Team 1 tested** (`6cf42a9`): `results/ms5/local-ms3-6cf42a9/`.
- **The §4.5.5 lease-under-load measurement**: `results/ms5/lease-load-4.5.5/`.
- [test-matrix.md](test-matrix.md) maps every claim to its test and run.

## Summary

| Team 1 section | Finding | Status | Main evidence |
|---|---|---|---|
| Abstract, 4.1.2, 4.5.2 | `attempt_no` not incremented on requeue | **Not reproduced** on `6cf42a9` or MS5: the probe compared two different tasks | `test_ms5_team1.py::test_the_same_task_always_gets_a_higher_attempt_number` (4 paths) |
| 4.1.3 | When the lease clock starts | Specified | spec §2 |
| 4.1.4 | Minimum lease | Specified, with measurements | spec §2, §7; `lease-load-4.5.5` |
| 4.1.5 | Stale owner after reassignment untestable | Now tested on the same task | same test as 4.1.2 |
| 4.1.6 | Empty output accepted | Specified (integrity, not content) | `ArtifactStoreTest`, `SchedulerStateMachineTest` |
| 4.1.7, 4.2.6, 4.6.2 | Pressure tests passed | Agreed | Team 1 probes; our equivalents |
| 4.2.2 | 10 s child-release delay | **Not reproduced**: no such scan exists. The child is released by the accepting command. | `test_a_child_is_claimable_as_soon_as_its_parent_success_is_accepted` |
| 4.2.3 | Duplicate `start` then 409 on success | **Not reproduced**: a repeated start returns the saved receipt and success is accepted | `test_a_repeated_start_returns_the_same_receipt_…` |
| 4.2.4, 4.6.5 | `PERMANENT_FAILURE` ignored, unlimited retry, `UNKNOWN` state | **Fixed** | `test_ms5_runtime.py` failure cases; `SpeculationTest` |
| 4.2.5 | "Uses the parents' outputs" not observable | Specified, and checked where observable | `assert_child_reads_winner`; `check_history` |
| 4.3.2–4.3.4 | Replay status codes and receipts undefined | Specified | `test_replays_return_saved_receipts_and_expired_reports_are_rejected_symmetrically` |
| 4.3.5 | Store does not enforce leases | Specified; stale objects reclaimed in MS5 | `SpeculationTest`, `ArtifactStoreTest` |
| 4.5.3 | `OPERATION_TIMEOUT_MS` attribution | Specified | `test_a_worker_operation_timeout_is_a_reported_failure_not_a_lease_expiry` |
| 4.5.4 | Tie-breaking for simultaneous readiness | Specified (task-id order) | `test_children_released_together_are_queued_in_task_id_order` |
| 4.5.5 | Metrics scan holds the lock; 1 s lease loses work | **Fixed** (bounded metrics) and measured; 5 s lease kept | `lease-load-4.5.5` |
| 4.6.1 (probes T1, T2) | Retries not visible in the API; P-REC settings not readable | T1: Limitation (fair-loss is an assumption about the network). T2: **Fixed**: `/v1/health` already gave the lease; MS5 adds the scan interval and every setting | `test_network_faults.py`; `scheduler-health.json` in each cluster test |
| 4.6.3, 4.6.4 | Scan latency, P-REC start time | Specified: both ends are scheduler timestamps; expiry is also checked on every command | crash tests on the cluster |
| 4.7.1 | Disk fill makes the store unusable | **Fixed** (capacity bound, clear error, reclaim) | `ArtifactStoreTest`, `SpeculationTest` |
| 2, 3, 5.1, 5.2 | Setup, limits, docs, comments | Addressed | README, spec §8, code comments |

## 2. System setup

**Team 1 observed.**
- DNS inside their WSL2 network was broken, so image pulls failed. They switched to Git Bash with Docker Desktop.
- One startup log line, `connection closed before all data received`.
- 105 passed and 2 skipped, matching our claim.

**Response.**
- The README's setup section lists these exact symptoms. The DNS failure is a host problem: Docker must be able to pull `maven`, `eclipse-temurin` and `python` images.
- The startup line is a transient Java HTTP client diagnostic logged while the stack starts. We saw it in our own MS2 verification too (`results/handoffs/step-13/VERIFICATION.md`). It has never coincided with a test failure, and no test depends on it.
- The two skips are the Hokea adapter tests that need the course `hokea` package (`tests/unit/test_hokea_adapter.py`). They run in the cluster runner.
- At MS5 the local suite has more tests. The current counts are in the report.

## 3. Known limitations

Team 1 lists six limitations. All are true. Specification §1, §5 and §8 now state each one with its MS5 status:

| Limitation | MS5 status |
|---|---|
| Scheduler state is not durable | Unchanged and out of scope. A restart starts a new run, and old-run requests get `409 STALE_RUN`. |
| Artifact-store failure is not recovered | Unchanged and out of scope. A temporary outage gives `503` with nothing accepted. |
| Permanently failing operations retry without bound | **Fixed.** A report with `retryable: false` fails the task and the job at once and cancels blocked descendants. `MAX_TASK_FAILURES` optionally caps retryable failures. The default is no cap, as in MS3. |
| Duplicate physical execution is possible | Still true, and now also deliberate: a backup copy runs the same operation. Only one success is ever accepted. External side effects are not exactly-once, so operations must be idempotent or write only to their attempt prefix, as all of ours do. |
| Saturation threshold unmeasured | Measured once locally at Team 1's scale (§4.5.5): 8,000 tasks and 160 clients finished in 110–113 s against a 108 s ideal. |
| No admission control; memory grows with history | Still true. MS5 measures about 12 KB of scheduler heap per task (mostly the retained event log). The scheduler image now runs with a 256 MB heap: one run holds about 20,000 tasks, and peak RSS was 315 MB at 8,000 tasks (§4.5.5). |

## 4.1 Safety property S1

### 4.1.2 (and the abstract, 4.5.2): "sequence number does not increment on re-queue". Not reproduced.

**Team 1 observed.** A claimed task was requeued, then "Worker B claimed the same task" and got `attempt_no = 1`. The abstract places this on lease expiry before `start()`. §4.1.2 places it on `report_failure`. §4.5.2 says expiry after `start()` does increment.

**Why the probe saw this.** The cited probe, `TestWrongAttemptPrefix` in `s1_probe/test_artifact_probes.py`, has two gaps:
- Its second claim does not check the returned `job_id` or `task_id`. It asserts only `identity_2["attempt_no"] == identity_1["attempt_no"] + 1`.
- The scheduler serves its ready queue in FIFO order, and a requeued task goes to the tail.

So if any other task is ready, for example left over by an earlier probe, the next claim returns that other task at its own attempt 1. Team 1 saw this "queue contamination" themselves in §4.1.5 and §4.2.1.

**What we tested.** `tests/integration/test_ms5_team1.py::test_the_same_task_always_gets_a_higher_attempt_number` checks all four requeue paths: failure before start, failure after start, expiry before start and expiry after start. Each run:
1. Holds job 1's task X as attempt 1.
2. Queues job 2 as a control.
3. Requeues job 1's X.
4. Claims twice:
   - The first claim returns **job 2's X at attempt 1**. This is what an unchecked probe records.
   - The second returns **job 1's X at attempt 2**, with a different output prefix.
5. Has the old holder report a success. It gets `409`, and the new holder's success is accepted.

**Results.**
- The test passes on MS5 (`results/ms5/local-make-test/`, `results/ms5/hokea-core/`).
- It also passes on the build Team 1 tested: scheduler and store jars built from `6cf42a9`, run with the MS3 wire format (`results/ms5/local-ms3-6cf42a9/`, 7 of 7 selected tests).
- The scheduler gives the next attempt number as `attempts.size() + 1` for every assignment of that task, whatever ended the previous attempt.

**Spec change.**
- The fencing token is the whole identity: run, job, task, attempt number and worker session.
- Attempt numbers are per task: two different tasks may both be at attempt 1.

Any formal rebuttal of this MS3 finding goes through Ahmad.

### 4.1.3: when the lease deadline begins. Specified.

The lease starts at **assignment**, that is, when the scheduler answers the claim. It is renewed by the accepted start and by each heartbeat. Our worker acknowledges start immediately after the claim, before downloading inputs. Specification §2 now says this and tells worker authors to call `start` promptly.

### 4.1.4: minimum viable lease. Specified, with measurements.

We agree that a lease shorter than the renewal round trip cannot work.

**The rule.** Specification §2 and §7 now say that `LEASE_TIMEOUT_MS` must exceed twice the longest renewal gap expected in the deployment. The gap is the heartbeat interval (`lease/5`) plus the heartbeat round trip.

**The measurements** (§4.5.5 load, 8,000 tasks and 160 clients, `results/ms5/lease-load-4.5.5/`):

| Lease | Runs | Lost leases | Worst renewal gap |
|---|---|---|---|
| 5 s | 5 | none | 1.9 s, 0.38 of the lease, so Team 1's 2× rule holds with a 2.6× margin |
| 1 s | 4 | in 2 runs | 0.53–1.01 of the lease |

**What we support.**
- 5 s is the supported default.
- 2 s appears only in targeted tests with little load.
- 1 s is not supported under load.

Team 1's own setup had about a 5 s round trip, so it needed a lease above 10 s. They used 30 s, which is consistent with this rule.

### 4.1.5: stale-owner rejection after reassignment untestable. Now tested.

**Team 1 observed.** Queue contamination made the probe skip.

**Response.** The 4.1.2 test above performs exactly this check on the same job and task. After reassignment, the old holder's success gets `409` and cannot change the accepted state. Team 1 also asked for a targeted claim; it is not needed, because the test identifies every claimed task and controls the queue.

### 4.1.6: output verification does not require a non-empty or correct result. Specified.

**The rule.** The scheduler verifies **integrity, not content**. Specification §3 (S1) now states it:
- Every declared output exists under the attempt's own prefix.
- Its length, SHA-256 and media type match the report.

A zero-length object is a valid object, and the store and client verify it like any other. Whether an empty or wrong value is a correct result of the operation is for the consuming operation and the worker to decide. Byzantine workers are out of scope.

**Tests.**
- `ArtifactStoreTest.anEmptyOutputIsIntegrityValidAndVerifiedLikeAnyOther`: an empty object is published and verified. A descriptor with a wrong length, digest or media type is rejected.
- `SchedulerStateMachineTest.malformedOrForeignOutputDescriptorsAreRejectedAndAnEmptyOutputIsAccepted`:
  - Negative length, a malformed or upper-case digest, an invalid media type, a size over 32 MiB, `..` in the key, a null descriptor, another task's key, another job's key and an `inputs/` key are each rejected with 400 or 413, with no state change.
  - An empty output is accepted.

### 4.1.7: pressure test of the enumerated S1 checks. Agreed.

Our suite keeps the same checks:
- `test_system.py::test_success_requires_published_correct_outputs`;
- `test_api.py::test_source_descriptors_are_verified_before_acceptance`.

MS5 adds the malformed and foreign-key cases above.

## 4.2 Safety property S2

### 4.2.2: "unbounded dependency propagation latency" (10,031 ms). Not reproduced.

**Code.** The scheduler has no dependency-propagation scan. Its only background tasks are:
- the lease scan (`LEASE_SCAN_MS`, 100 ms);
- metrics collection;
- the MS5 object reclaimer.

None of them touches dependencies. The command that accepts the parent's success also:
- records `dependency_satisfied` for each child;
- makes a child whose last parent succeeded READY, all under the same lock;

before the HTTP 200 is sent (`SchedulerCore.report`, "Dependency release" comment).

**Test.** `test_ms5_team1.py::test_a_child_is_claimable_as_soon_as_its_parent_success_is_accepted` checks:
- The child is claimable on the very next claim.
- `dependency_satisfied` cites the parent's success event sequence.
- The parent's `task_succeeded`, the `dependency_satisfied` and the child's `task_ready` carry one request id and consecutive sequence numbers: one command, with nothing in between.
- The child became READY within 50 ms of the acceptance event on the scheduler clock (`child-release.json` in each run directory).

**Measured.**

| Run | Child READY after the parent's acceptance (scheduler clock) | Child claimed after the parent's 200 (client clock) |
|---|---|---|
| Course cluster (CORE) | 0.13 ms | 10.6 ms |
| Local (LOCAL) | 0.38 ms | 6.2 ms |

The test passes on `6cf42a9` as well. Team 1's 10 s figure was therefore not the scheduler's release delay. Their own report measures a Windows Docker round trip of about 5,000 ms (§4.1.4), so two round trips (report, then claim) account for their figure.

Our first cluster run of this test failed, for a reason inside the test: it timed from the moment the report command *started*, not from the acceptance. On a cold one-CPU Pod, the scheduler's first-ever report took 59 ms before acceptance, while the child still became READY 0.17 ms after the acceptance. The test now times from the acceptance event and checks the single-command structure above. Both runs are kept in `results/ms5/hokea-core/`.

**Likely cause of Team 1's 10 s.** Their client measured about 5 s per request on their Windows Docker host (§4.1.4, §4.6.4). Their probes use `http://localhost`, and their measurement spans the parent's report response plus at least one claim round trip. We cannot confirm the cause from the report.

**Spec change.** S2 says an accepted success releases its children atomically, before the reply is sent.

### 4.2.3: duplicate `start()` accepted but completion invalidated. Not reproduced.

**Code.** `start` is idempotent per attempt. A repeated start with the same identity returns the saved start receipt byte for byte and records no second `task_started`.

**Test.** `test_ms5_team1.py::test_a_repeated_start_returns_the_same_receipt_and_the_attempt_can_still_succeed` calls `start` twice, checks that the two responses are identical, then publishes the output and reports success. The success gets `200`. The test passes on MS5 and on `6cf42a9`.

**Why we can't explain Team 1's 409.** Their probe (`TestStartIdempotency`) prints only the status of its cleanup report, not the body, so we cannot tell which check returned 409.

**Spec change.** S2 says `start` is idempotent per attempt.

### 4.2.4: child state after a parent's permanent failure. Fixed.

**MS3 behavior.** MS3 had no permanent failure: every failure was retried.

**MS5 behavior.**
- The failure report carries `retryable`.
- `retryable: false` is permanent:
  - The task becomes `FAILED`.
  - The job becomes `FAILED`, with a `job_failed` event, reason `PERMANENT_FAILURE`.
  - Every blocked descendant becomes `CANCELLED`, with a `task_cancelled` event, reason `ANCESTOR_FAILED`.
- Exception: if a live backup or original copy of the same task still runs, it may still win, so the task waits for it.
- A retryable failure requeues the task with a higher attempt number. With `MAX_TASK_FAILURES=n`, the n-th retryable failure fails the job with reason `RETRY_LIMIT`.

**Tests.**
- `test_ms5_runtime.py::test_a_permanent_failure_fails_the_job_and_cancels_blocked_descendants`
- `test_ms5_runtime.py::test_a_retryable_failure_is_retried_and_counted`
- `test_ms5_team1.py::test_a_worker_operation_timeout_is_a_reported_failure_not_a_lease_expiry` (retry cap)
- the failure-order cases in `SpeculationTest`

### 4.2.5: "uses" cannot be verified externally. Specified, and checked where observable.

**What is observable.**
- The scheduler binds each child to exact descriptors of the accepted parent outputs: key, length, SHA-256 and media type.
- The binding is in the child's assignment, in the `task_assigned` event (`inputs`) and in the attempt snapshot.
- The worker verifies each input against its descriptor before running.

**Checks.**
- The history checker rejects a child whose inputs are not the winner's exact objects (`test_history_checks.py`).
- The runtime tests read the bytes the child actually consumed and compare them with the winner's (`assert_child_reads_winner`).

**What remains a conformance obligation.** That an honest worker actually uses those bytes in its computation is a worker obligation. Specification §3 now says so.

### 4.2.6: pressure test of S2 preconditions. Agreed.

## 4.3 Safety property S3

### 4.3.2: duplicate SUCCESS response. Specified.

**The rule.** An exact replay of an accepted report returns `200` with the original receipt unchanged: run, the same `scheduler_event_seq` and the same disposition. The scheduler records one `completion_duplicate` event and no second success. A worker must treat the receipt, not the status code, as the record of acceptance.

**Test.** `test_ms5_team1.py::test_replays_return_saved_receipts_and_expired_reports_are_rejected_symmetrically`.

### 4.3.3: expired-attempt rejection code. Specified.

**The rule.** An attempt whose lease has expired receives `409 {"error":{"code":"LEASE_EXPIRED"}}` for both SUCCESS and FAILURE reports. Neither changes the snapshot. A worker that gets `LEASE_EXPIRED` must abandon that identity.

**MS5 addition.** A copy that lost a race gets `409 ATTEMPT_CANCELLED` and, on heartbeats, `STOP`.

**Test.** Same test as 4.3.2. It compares the snapshot before and after the two late reports.

### 4.3.4: exact failure replay. Specified.

**The rule.** A failure replay returns `200` with the saved receipt and does **not** requeue the task again. The test counts exactly one `task_failed` and two `task_ready` events: the initial one and one requeue.

**Retries.** Retryable failures are retried without limit by default; `MAX_TASK_FAILURES` sets a cap. Permanent failures are terminal (4.2.4).

### 4.3.5: the artifact store does not enforce lease validity. Specified; stale objects reclaimed.

**The rule.** The store is deliberately lease-unaware: it accepts any upload under `runs/…` and never checks scheduler state. Isolation comes from two things:
- Every attempt has its own prefix.
- **Consumers never choose keys.** A child receives only the descriptors of accepted outputs, and the scheduler accepts only objects under the reporting attempt's own prefix.

So a stale upload can exist, but it can never be accepted or consumed.

**MS5 additions** (`RECLAIM_OBJECTS=true`, used in the MS5 runs):
- The scheduler deletes the declared output keys of every copy that can no longer be accepted (cancelled, expired or failed).
- It deletes them again after a stop is confirmed, to catch late uploads.
- Accepted outputs and source inputs are never deleted. The store allows `DELETE` only for `runs/` keys (`inputs/` returns `403`).

**Remaining limit.** A late writer can still upload after the last reclaim pass. Such objects are unreachable but take space until an operator removes them. The store cap (4.7.1) bounds the total.

**Tests.** `ArtifactStoreTest`; `SpeculationTest` reclaim cases.

## 4.5 Liveness property L1

### 4.5.2: `attempt_no` increments after RUNNING→EXPIRED. Agreed.

It also increments after ASSIGNED→EXPIRED; see 4.1.2.

### 4.5.3: `OPERATION_TIMEOUT_MS` attribution. Specified.

**The rule.** `OPERATION_TIMEOUT_MS` is enforced by the worker, not the scheduler:
- When a local operation exceeds it, the worker interrupts the operation and reports a retryable failure with code `OPERATION_TIMEOUT`, while its lease is still valid.
- The scheduler records `task_failed`, not `lease_expired`.
- `lease_expired` means the scheduler heard nothing in time: a crash, a pause, a partition or lost heartbeats. The scheduler cannot tell these causes apart (see 4.6.4).

**Test.** `test_ms5_team1.py::test_a_worker_operation_timeout_is_a_reported_failure_not_a_lease_expiry`. With a 1 s timeout, a 3 s task and `MAX_TASK_FAILURES=2`, the worker reports two `OPERATION_TIMEOUT` failures, no lease expires, and the job fails with `RETRY_LIMIT`.

**Team 1's probe.** It stopped the worker container, so no worker was there to enforce the timeout, and the only possible signal was `lease_expired`.

### 4.5.4: no tie-breaking for simultaneous readiness. Specified.

**The rule.** Ready order is a total order, kept as `ready_seq` in every snapshot:
- Root tasks of a job enter the queue when the job is accepted.
- A requeued task goes to the tail.
- Children released by one accepted success enter the queue in ascending `task_id` order, because the job keeps its tasks sorted by id. Each gets its own `ready_seq`.

**Speculation and FIFO.** Backups never disturb this order: a claim gets a backup only when the ready queue is empty.

**Test.** `test_ms5_team1.py::test_children_released_together_are_queued_in_task_id_order` declares children as C2, C1, C3 and observes claims C1, C2, C3 with increasing `ready_seq`.

### 4.5.5: a renewing worker loses its lease under metrics load. Fixed and measured.

**The cause.** In MS3, `GET /v1/metrics` walked every job, task and attempt while holding the scheduler lock. At a 1 s lease, a single call (2,079 ms in Team 1's run) could exceed the lease.

**The fix.**
- Metrics now copy fixed-size windows (the last 10,000 samples) and incrementally maintained gauges under the lock.
- Percentiles are computed after the lock is released.
- The cost of a metrics call under the lock no longer grows with history.

**Measurement** (local, off shared infrastructure, at Team 1's scale: 8,000 tasks in 80 jobs; 150 workers running the real protocol plus 10 metrics pollers every 100 ms; 2 s tasks; old `6cf42a9` against new code; 1 s and 5 s leases; ten runs). Full write-up: `results/ms5/lease-load-4.5.5/README.md`.
- Metrics p99 fell from 29.3 ms to 23.1 ms at a 256 MB heap, and to 14.8 ms at 512 MB. Heartbeat p99 fell from 6.1 ms to 4.4 ms and 4.0 ms.
- Progress does not depend on the lease at this load. Every run finished all 8,000 tasks in 110–113 s against a 108 s ideal.
- 5 s: no expiries in 5 runs, worst renewal gap 0.38 of the lease.
- 1 s: worst gaps 0.53–1.01 of the lease. Leases were lost in 2 of 4 runs: once during the submission burst on the old code, and three times at the end under heap pressure on the new code at a 128 MB heap.
- **We keep 5 s.**

**A second finding.** The scheduler retains about 12 KB per task. At the old 128 MB heap the new code ran out of memory at the end of both 128 MB runs. The scheduler image now uses `-Xmx256m` (no OOM; peak RSS 315 MB inside the 512 MiB limit).

**What this does not measure.** These are local latencies of individual requests. They are not the cluster job-completion p99 of the plot twist, which is reported separately.

## 4.6 Liveness property L2

### 4.6.1: probes T1 and T2. T1 is a limitation by design; T2 is fixed.

Team 1's L2 test design reports two probes as observability limits rather than violations.

**T1: the fair-loss assumption cannot be verified through the scheduling API.** True, and by design. Fair-loss is an assumption about the network (specification §2: repeated retries eventually get through), not something the scheduler can observe. A reply shows that a request arrived, not how many tries it took. We check behavior under loss from outside the API instead:
- A per-worker message proxy drops, delays, duplicates and reorders messages. Each injected fault is recorded next to the history (specification §5).
- `test_network_faults.py` has 7 tests, including `test_lost_claim_and_start_replies_are_replayed_from_receipts` and the chaos campaign. They check that retries are answered from saved receipts and that every guarantee still holds.
- These tests run in the native suite only ([test-matrix.md](test-matrix.md), "Local only"), because the proxy is in-process.

**T2: P-REC's parameters are not readable from any endpoint.** Partly not reproduced, and fixed in MS5:
- On `6cf42a9`, the commit Team 1 tested, `GET /v1/health` already returned `lease_timeout_ms`. Our worker reads its heartbeat interval from it.
- MS5 adds `scan_interval_ms` and every effective scheduler setting (`settings`) to the same response. The test fixture records the response for every test, for example `results/ms5/hokea-core/runs/acceptance-hokea-20261208T052824-9061f796/test_artifact_staging_atomic_publication_and_conflicts/scheduler-health.json`.
- The `+ 2 s` in P-REC is a constant of the specification (§6), not a setting, so there is nothing to read.

### 4.6.2: P-REC bound and fencing token under reassignment. Agreed.

Our cluster crash tests measure the same bound from scheduler timestamps (4.6.4):
- `test_worker_crash.py`;
- `test_crash_rerun_bounded.py`;
- `test_ms5_runtime.py::test_crash_recovery_without_a_backup_still_requeues_after_the_lease`.

### 4.6.3: scan detection latency exceeds `LEASE_SCAN_MS`. Specified.

**The rule.** `LEASE_SCAN_MS` is the nominal interval of a fixed-delay timer, not a hard real-time bound. Two details keep detection prompt when an idle worker exists:
- The scheduler also applies expiry at the start of **every** command. So when an idle worker polls (every `POLL_INTERVAL_MS`, 100 ms), its claim itself expires the overdue lease and can receive the requeued task, even if the timer thread is late.
- The P-REC bound (`lease + 2 s`) assumes the scheduler process is scheduled normally. Specification §6 now says so and excludes scheduler pauses.

**Team 1's 3 s and 20 s gaps.** They were measured with a stopped worker and client-side timestamps over a ~5 s round trip, so they include that round trip; see 4.6.4.

### 4.6.4: P-REC start time not observable. Specified.

**How recovery is measured.** Both ends are scheduler timestamps, exported in the API:
- `last_alive_elapsed_ns` on the expired attempt and in its `lease_expired` event (T_accept in Team 1's terms);
- `assigned_elapsed_ns` on the new attempt's `task_assigned` event.

So recovery time = `assigned_elapsed_ns(new) − last_alive_elapsed_ns(old)` on one monotonic clock, with no client round-trip error. The cluster crash tests assert this bound.

**Failure cause.** All silent failures do produce the same `lease_expired`; the scheduler cannot and does not claim to tell them apart. The test harness records the injected fault, and Hokea records its own fault timeline next to each history, so evidence can tell them apart.

### 4.6.5: unlimited retry, no terminal state, `UNKNOWN` job state. Fixed.

**MS5 behavior.**
- See 4.2.4 for the terminal failure state.
- The task snapshot now has `failure_count` and `permanent_failure`.
- The job snapshot always has `state` (`ACCEPTED`, `RUNNING`, `SUCCEEDED` or `FAILED`), plus `failed_task_id` and `failed_elapsed_ns`.

`UNKNOWN` was the probe's fallback for a state it did not find. It is not a scheduler state, and MS5 never needs it.

## 4.7 Other

### 4.7.1: stale artifacts fill the disk. Fixed.

**MS5 behavior.**
- `MAX_STORE_BYTES` bounds stored plus in-flight bytes.
- An upload that would exceed the cap gets `507 {"error":{"code":"STORE_FULL","message":"… N bytes requested, M of CAP available"}}` before its body is stored, and leaves no partial object.
- With `RECLAIM_OBJECTS=true` the scheduler frees the space of copies that can never be accepted (4.3.5).
- Accepted outputs and live inputs are never deleted.

**Tests.** `ArtifactStoreTest`: cap, 507, and no partial object; space comes back after a delete. `SpeculationTest`: reclaim of cancelled and expired copies only.

**Remaining limit.** Uploads are not authenticated, so a malicious client can still fill the cap with `inputs/` objects, which are never deleted automatically. Authentication and quotas are out of scope, so the cap must be sized by the operator.

## 5. Discussion

### 5.1 Documentation and structure. Addressed.

- The README now starts with a directory guide, a getting-started path and a section on writing a test against the harness.
- The README and `deploy/hokea/README.md` hold the course-cluster steps (`package_runner.py --suite core|benchmark`).
- Historic MS2 and MS3 documents are kept unchanged as records. The MS5 documents are:
  - [specification.md](specification.md);
  - [test-matrix.md](test-matrix.md);
  - this file;
  - the report.
- Code comments now explain ownership, leases and fencing, speculation, winner selection, failure handling and dependency release, at:
  - `SchedulerCore` class comment;
  - `Settings`;
  - `report` ("Dependency release");
  - the speculation helpers;
  - `SchedulerMain` (background scan);
  - `ArtifactMain` (capacity).

### 5.2 Key recommendations. All handled.

| Recommendation | Where it is handled |
|---|---|
| Fencing token on requeue | 4.1.2: already incremented; probe gap explained; tested on 4 paths |
| Metrics endpoint and lock scope | 4.5.5: fixed and measured |
| Lease configuration (2× rule) | 4.1.4: specified with measurements |
| Permanent failure semantics; document all job states | 4.2.4, 4.6.5: fixed |
| Dependency propagation scan; `start` idempotency | 4.2.2, 4.2.3: there is no scan; `start` is idempotent; both specified and tested |
| Output verification scope | 4.1.6, 4.2.5: integrity, not content; specified |
