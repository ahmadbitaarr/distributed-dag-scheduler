# Distributed DAG Task Scheduler: MS5 Report

Team 6 (Ahmad and Labib). CS4094, December 8, 2026.

## 1. Problem

A video platform turns each upload into a DAG of tasks: inspect, two transcodes, a thumbnail, subtitles, then publish. Some tasks can run in parallel; others must wait for their parents. Our system runs such DAGs on a pool of workers and keeps three promises when workers crash, stall or lose messages:
- a task completes only on an accepted, verified success;
- a task never runs before its parents;
- one logical task is never recorded as completed twice.

MS5 added two pressures:
- **The plot twist.** One worker becomes 5× slower but keeps heartbeating, so leases never expire, yet it drags out every job that touches it. The target is that the p99 job-completion time with one such worker is at most 1.25× the p99 with ten healthy workers.
- **Team 1's red-team report** on our MS3 system: one claimed safety violation, one liveness violation and fifteen specification gaps.

## 2. Design overview

```
 client ──submit/status──▶  SCHEDULER (one process, one lock, in-memory state, leases, backups)
   │                          ▲   claim / start / heartbeat / report / stopped (workers pull)
   │ upload/fetch             │
   ▼                        WORKERS (one task each; heartbeat every lease/5; stop on STOP)
 ARTIFACT STORE ◀──get inputs / put outputs (immutable, SHA-256 verified, per-attempt keys, capped)
```

**Scheduler.** A single Java 21 process.
- Every decision is made inside one command under one lock, in `SchedulerCore`. A decision is atomic with respect to every other.
- State lives in memory, together with an append-only event log that tests export and check.

**Workers.** Workers pull work; the scheduler never calls them.
- Each worker claims a task, acknowledges the start, renews its lease by heartbeat, fetches and verifies its inputs, runs the operation, uploads its outputs under its attempt's own key prefix, and reports.
- An attempt is identified by (run, job, task, attempt number, worker session). The attempt number counts per task and fences out stale copies.

**Artifact store.** The store holds immutable objects verified by SHA-256. The scheduler accepts a success only after checking every declared output in the store.

**What MS5 adds.**
- **Speculation.** The scheduler knows how long comparable tasks take: the median of recent accepted run times for the same operation and size. When a running copy exceeds 1.5× that median (or a fallback with no history), the scheduler marks the task as wanting a backup. The next idle worker on a different session gets a second copy, with its own lease, attempt number and output prefix.
- **Winner.** The first valid success the scheduler accepts wins, atomically: in that one command the winner's outputs become the task's outputs, the other copy is cancelled, and the children are released, bound to the winner's exact objects.
- **Stop.** The cancelled copy gets `STOP` on its next heartbeat, and on every heartbeat after that. Its worker interrupts the operation, kills any child process, sends no report and confirms the stop. Any late report or start gets `409 ATTEMPT_CANCELLED`, even if the stop was never delivered.
- **Slow-worker inference.** The scheduler infers slowness from observed run times. It never reads the worker's slowdown setting. After two slow observations, a session gets no backups, and it takes ordinary ready work only after the work has waited 300 ms. Healthy workers therefore get it first.
- **Failures.** A report can now say a failure is permanent (`retryable: false`). A permanent failure ends the task and the job and cancels blocked descendants, unless the task's other copy is still running and may yet win. An optional cap limits retryable failures.
- **Bounded metrics and storage.** Metrics copy fixed-size windows under the lock and compute outside it. The store can be capped (`507 STORE_FULL`), and the scheduler reclaims objects of copies that can never be accepted.

Every MS5 behavior is **off by default**, so the MS3 test suite and deployments behave exactly as before. The MS5 runs and the benchmark turn speculation on.

## 3. Key choices and rejected alternatives

| Choice | Why | Rejected alternative |
|---|---|---|
| The scheduler's acceptance decides the winner | Acceptance is one atomic command that also verifies outputs, so exactly one copy can win and children see only its bytes | "First upload wins": uploads are not coordinated, and a half-checked upload could be consumed |
| Infer slowness from run times | The scheduler must not trust a worker to say it is slow; this also covers slowness from any cause | Reading `WORKER_SLOWDOWN` or a worker-reported speed (forbidden by the assignment, and Byzantine-unsafe) |
| Backups only when the ready queue is empty, at most two live | Keeps FIFO order for normal work and bounds wasted work | Preempting queued work for backups; unlimited backups |
| Keep the original eligible to win | A slow-looking copy may be nearly done; cancelling it could lose the result | Cancelling the original when the backup starts |
| Explicit STOP plus rejection of late messages | The stop is an optimization; safety does not depend on delivering it | Relying on the lease to expire the loser (wastes a slot for the whole run) |
| Slow-session grace instead of banning | A suspected-slow worker still helps under overload | Blacklisting the session (loses capacity if the inference is wrong) |
| Stay single-process with one lock | Our measured load is far below the lock's limit; atomic decisions keep safety simple | Sharding or replicated scheduler (out of scope; much harder to verify) |
| Keep 5 s leases | Measured 2.6× margin under Team 1's load; 1 s lost leases | Shorter leases for faster recovery |

## 4. Changes since MS3

| Area | MS3 | MS5 |
|---|---|---|
| Copies per task | One live copy | Original plus at most one marked backup on another session |
| Winner | Only one copy, so no race | First accepted success, atomically; the loser is stopped and late messages are rejected |
| Failure | Every failure retried without limit | Permanent failure ends the job; optional retry cap; `failure_count`; `FAILED` and `CANCELLED` states |
| Metrics | Full history scan under the lock | Bounded windows, computed outside the lock |
| Store | Unbounded; orphans kept | Optional cap with `507 STORE_FULL`; reclaim of non-accepted copies; `DELETE` only under `runs/` |
| Scheduler heap | 128 MB | 256 MB (MS5 measured about 12 KB per task) |
| Cluster tests | 4 MS3 tests | The `core` suite (every Hokea-compatible MS3 and MS5 test) and the `benchmark` suite |
| Specification | MS3 | S1–S3, L1, L2 and P-REC revised for two related copies; P-TWIST added; Team 1 clarifications |

## 5. The plot twist

### 5.1 How a slow worker is handled: one verified race

The trace below is from the course cluster (commit `769aae6`, namespace `team-06`, evidence `results/ms5/hokea-core/runs/acceptance-hokea-20261208T052824-9061f796/test_a_backup_beats_a_slowed_worker_and_the_loser_is_stopped/`). It comes from the test `test_a_backup_beats_a_slowed_worker_and_the_loser_is_stopped`, in which worker-1 runs every operation 5× slower and worker-2 is normal. Task X writes a value; its child Y adds 4 to whichever copy of X won.

| ms | seq | event | task | attempt | role | worker | detail |
|---:|---:|---|---|---|---|---|---|
| 0 | 1 | `job_submitted` |  |  |  |  |  |
| 1 | 2 | `task_ready` | X |  |  |  |  |
| 25 | 4 | `task_assigned` | X | 1 | original | worker-1 |  |
| 240 | 5 | `task_started` | X | 1 | original | worker-1 |  |
| 1762 | 6 | `speculation_triggered` | X | 1 |  | worker-1 | running 1524 ms > threshold 1500 ms (fallback, 0 samples) |
| 3823 | 8 | `task_assigned` | X | 2 | backup | worker-2 | backup of attempt 1 |
| 3989 | 9 | `task_started` | X | 2 | backup | worker-2 |  |
| 6334 | 10 | `task_succeeded` | X | 2 | backup | worker-2 | accepted; winner attempt 2, cancels [1] |
| 6335 | 11 | `attempt_cancelled` | X | 1 | original | worker-1 | PEER_WON, ran 6103 ms |
| 6335 | 12 | `dependency_satisfied` | Y |  |  |  | parent X attempt 2 |
| 6335 | 13 | `task_ready` | Y |  |  |  |  |
| 6349 | 15 | `task_assigned` | Y | 1 | original | worker-2 | reads value = X/2 |
| 6404 | 16 | `task_started` | Y | 1 | original | worker-2 |  |
| 6599 | 17 | `task_succeeded` | Y | 1 | original | worker-2 | accepted; winner attempt 1, cancels [] |
| 6599 | 18 | `job_completed` |  |  |  |  | SUCCEEDED |
| 7250 | 19 | `attempt_stop_sent` | X | 1 |  | worker-1 | STOP via heartbeat |
| 7274 | 20 | `worker_stop_confirmed` | X | 1 |  | worker-1 | interrupted=True, child processes alive 0, stop latency 3.2 ms |

Times are milliseconds after the job was accepted; `seq` is the scheduler's event number. [ms5-winner-trace.md](ms5-winner-trace.md) explains the trace row by row.

**What the trace shows.**
1. The slowed original kept heartbeating (its lease was renewed 6 times), so its lease never expired. Lease-based recovery alone would never have stepped in, and the job would have waited for the slow copy.
2. The scheduler triggered a backup from run time alone, once X had run past the 1.5 s fallback threshold. It gave the backup to worker-2 on worker-2's first claim, when its Pod had started (3.8 s).
3. The backup's success was accepted. In that same command (events 10–13, one request) the original was cancelled and Y was released, bound to `…/X/attempts/2/value`.
4. The slowed worker received STOP on its next heartbeat, interrupted its operation and confirmed the stop 24 ms later. It never reported.
5. Y read the backup's bytes. The job completed once, at 6.6 s instead of about 10.6 s.

**The other winner path.** In `test_the_original_wins_when_its_backup_is_slower_and_the_backup_is_stopped` the original wins, the backup is cancelled and stopped, and Y reads attempt 1's bytes. `test_ms5_protocol.py` forces each winner over HTTP with different bytes per copy. It also races two valid reports at the same instant: exactly one is accepted. The winner's report is replayed for its saved receipt, and the loser's delayed report and start are rejected.

### 5.2 Measured comparison

**Setup.** The benchmark runs inside the course cluster: services in `team-06` are reachable only there.
- **Fleets.** Each fleet has a fresh store, a fresh scheduler and ten one-CPU workers. In the slow fleet one worker runs every operation 5× slower and heartbeats normally.
- **Workload.** Both fleets get the same seeded open-loop workload: chains A→B→C→D and fork/joins A→{B,C,D}→E, task durations 300, 600 or 900 ms, Poisson arrivals at 1 job/s, and 10 warm-up jobs before 100 measured jobs.
- **Settings.** The same speculation settings in both fleets: multiplier 1.5, fallback 2 s, minimum 200 ms, at most 2 live backups, slow grace 300 ms.
- **Trials.** Three paired trials in alternating order.
- **Scoring.** Job time is the scheduler's completion time minus its acceptance time. p99 is the nearest-rank value at rank ⌈0.99·n⌉.
- **Calibration.** A separate run with speculation off confirmed that the slowed worker takes 4.63× as long as a normal worker and keeps renewing.

| Trial | Ran first | Healthy p50 / p99 (ms) | Slow p50 / p99 (ms) | p99 ratio | Backups in the slow fleet (won by the backup) |
|---|---|---|---|---|---|
| 1 | healthy | 2,491 / 3,624 | 2,487 / 4,657 | **1.2852** | 4 (4) |
| 2 | slow | 2,443 / 3,728 | 2,445 / 3,701 | 0.9927 | 2 (2) |
| 3 | healthy | 2,427 / 3,421 | 2,474 / 3,419 | 0.9994 | 2 (2) |
| **Pooled, 300 jobs per fleet** | | 3,691 (p99) | 3,706 (p99) | **1.0040** | 8 (8) |

The healthy fleets never speculated, and no lease expired in any fleet. Every planned job in every fleet completed exactly once with the right result. Evidence: `results/ms5/hokea-p99/full/runs/acceptance-hokea-20261208T062704-b9c7baea/` (`p99-score.md`, and `p99-fleet.json` per fleet).

**Verdict: PASS.** The plan's criterion is the pooled comparison at 300 measured jobs per fleet. Slow-fleet p99 ÷ healthy-fleet p99 = 3,705.7 ÷ 3,690.8 = **1.0040**, against a target of ≤ 1.25. The medians differ by at most 2% in every trial.

**Trial 1 alone missed the target, at 1.2852.** The plan asks us to report each pair, and we do. With one slow worker in ten, a job loses about 1 s whenever one of its tasks starts on the slow worker: speculation first waits until the task has run 1.5× the median of comparable tasks, and then a free worker must run the backup.

- **Before the slow worker is identified.** In every slow fleet it got two tasks before the scheduler suspected it. Each was rescued by a backup, and these fell in warm-up jobs or in jobs outside the tail.
- **After that.** The scheduler gives the suspected worker ordinary work only when that work has waited 300 ms with no healthy worker free. In trial 1 this happened twice, during bursts of arrivals (waits of 352 and 353 ms). Backups rescued both tasks, but those two jobs took 4.66 s and 4.79 s instead of about 3.6 s.

With 100 jobs, p99 is the second-slowest job, so those two set trial 1's p99. In trials 2 and 3 no such wait occurred. Pooled over 300 jobs, p99 is the fourth-slowest job, and the ratio is 1.0040.

**What would tighten the tail.** A longer slow-worker grace (`SPECULATION_SLOW_GRACE_MS`) or a lower multiplier would reduce the time a job spends on the slow worker, at the cost of idling it under overload or of more backups. We did not tune after seeing this result: the settings are the ones fixed before the pilot.

## 6. Team 1's findings

[ms5-red-team.md](ms5-red-team.md) answers every section of Team 1's report with the observed behavior, our MS5 action or explanation, and the evidence path. The main points:

- **The claimed S1 violation (§4.1.2) is not reproduced.** Team 1 reported that a requeued task came back with the same attempt number. Their probe never checked *which* task its second claim returned. Our FIFO queue hands out any other ready task first, at that task's own attempt 1. We tested all four requeue paths (failure or expiry, before or after start) with a control job queued alongside. The same job and task always came back as attempt 2, on MS5 and on jars built from the `6cf42a9` commit Team 1 tested.
- **The L1 violation (§4.5.5) is fixed.** Metrics no longer scan history under the lock. We measured at Team 1's scale (8,000 tasks, 160 clients):
  - metrics p99 fell from 29.3 ms to 23.1 ms;
  - a 5 s lease never expired (worst renewal gap 0.38 of the lease);
  - a 1 s lease lost leases in 2 of 4 runs, so we keep 5 s.

  The measurement also showed the scheduler retains about 12 KB per task, so we raised its heap to 256 MB.
- **Fixed:** permanent failure semantics, a terminal job state, failure counts (§4.2.4, §4.6.5), and the disk-fill attack (§4.7.1: capped store, clear error, reclaim).
- **Not reproduced, with tests:**
  - the 10 s child-release delay (§4.2.2): no propagation scan exists, and the child is released by the accepting command;
  - the duplicate-start problem (§4.2.3): a repeated start returns the saved receipt and the success is accepted.
- **Specified and tested** (the rest of the gaps):
  - when the lease starts and how to choose it;
  - integrity versus content checking;
  - replay receipts and status codes;
  - symmetric `LEASE_EXPIRED`;
  - the worker-side operation timeout;
  - ready-order tie-breaking;
  - P-REC measured on scheduler timestamps.

## 7. Evidence

[test-matrix.md](test-matrix.md) maps every claim to its test, run and evidence path. Summary:

| Run | Where | Result |
|---|---|---|
| JUnit (`mvn -B verify`) | Local harness container | 109 passed |
| `make test` (all pytest suites) | Local harness container, release candidate `6d2a506` | 142 passed, 2 skipped (they need the course `hokea` package), 0 failed; all 72 exported evidence directories pass the offline history checker |
| `core` suite | Course cluster, `team-06` | 87 of 87 passed at `769aae6`, images pinned by digest; all 56 evidence directories pass the offline checker. The first attempt (`277626c`) had 70 passed, 2 failed, 15 errors: the package omitted a sample file the checker tests read, and one test timed the wrong interval. Both are fixed, and both runs are kept |
| `benchmark` suite | Course cluster, `team-06` | 8 of 8 passed at `6d2a506`; pooled p99 ratio **1.0040** (PASS); trial 1 alone 1.2852; calibration 4.63×. The first full run passed too, but its evidence was lost in copy-out, so it was rerun |
| Team 1 rechecks on the MS3 build `6cf42a9` | Local, native | 7 of 7 selected tests pass |
| Lease under load (§4.5.5) | Local, ten runs | See §6 |

**Exported evidence.** Every service-backed test exports:
- the scheduler's full event history, snapshots and metrics;
- each worker's log;
- the effective scheduler settings;
- on the cluster, Hokea's metadata and fault timeline.

`check_history` runs on every history inside the tests, and `python -m tests.harness.check_evidence` rechecks any saved directory.

## 8. Limitations and open items

- **Memory grows with tasks per run.** The scheduler keeps its event log in memory, about 12 KB per task, so a 256 MB heap holds about 20,000 tasks per scheduler run. Long-lived deployments would need a bounded or persisted log. Benchmarks use a fresh scheduler per fleet.
- **No durability or failover.** A scheduler restart starts an empty run. The artifact store is assumed available and correct.
- **Duplicate execution is deliberate.** A backup repeats the operation, and an expired worker may keep running. Only one success is accepted, but external side effects are not exactly-once.
- **Not everything runs on the cluster.** Kubernetes cannot pause a Pod, and the message proxy is in-process, so pause, partition and message-loss tests run only locally. On the cluster, "silence" is a Pod deletion.
- **Stale uploads.** An object uploaded by a dead copy after the last reclaim pass remains until removed. Uploads are not authenticated, so a malicious client can fill the store up to its cap.
- **Lease choice is environmental.** 5 s is supported. 1 s is not, under load.
- **Single-trial local load measurement.** §4.5.5 is one trial per configuration on one laptop.
- **The p99 tail depends on when the slow worker gets work.** At 100 jobs per trial, one trial missed 1.25 (1.2852); the pooled 300-job comparison passes (1.0040). §5.2 explains the mechanism and what would tighten it.
- **Our first cluster attempts needed fixes.** Packaging omitted a sample file, one test timed the wrong interval, and the first full benchmark's evidence was too large to copy out. All are fixed, and every attempt is kept and described in `results/ms5/README.md`.

## 9. What we would do differently

- **Plan for evidence portability from the start.** Running on Kubernetes (no pause, no host networking, a 900 KB test payload) forced late changes to the tests. Designing the fault hooks for every backend first would have saved a day.
- **Bound the event log early.** The in-memory history made checking easy, but it is now the main capacity limit.
- **Probe red-team findings against the exact commit immediately.** The disputed attempt-number finding took one test to settle, but only once we tested the same task on Team 1's commit.

## 10. Reproduction

1. **Local suite.** Run `make test` (README, "Quick start").
2. **Course cluster.** `deploy/hokea/package_runner.py --suite core|benchmark`, then `hokea test` (README, "Running on the course cluster").
3. **Scoring.** Rescore copied-out benchmark results with `python -m benchmarks.ms5_p99 <run directory>`.

Exact commands, image digests, run labels and counts are in [results/ms5/README.md](../results/ms5/README.md).
