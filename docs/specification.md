# Distributed DAG Task Scheduler: MS5 Specification

This specification defines the behavior we require from the MS5 scheduler: the system model, the safety and liveness properties, the faults we handle, and the performance we measure. The MS1 statements are reproduced unchanged. The text after each statement is the implemented MS5 contract.

**What changed since MS3.**
- **Speculative backups:** two related copies of one task may run at once, but only one success is ever accepted.
- **Permanent failures:** they now end a job.
- **Bounded metrics and storage.**
- **Clarifications Team 1 asked for.** Section 10 lists every change, and [ms5-red-team.md](ms5-red-team.md) answers Team 1 section by section.

**Related documents.**
- [test-matrix.md](test-matrix.md): which test and which run support each claim.
- [api.md](api.md): request formats.
- [evidence.md](evidence.md): event formats.

## 1. Overview

Original MS1 statement:

"We are building a fault-tolerant distributed task scheduler for a video-processing platform. Each uploaded video creates a directed acyclic graph (DAG) of tasks such as transcoding, thumbnail generation, subtitle generation, and publishing. Some tasks can run in parallel, while others must wait for their dependencies. The system consists of one scheduler and multiple worker nodes. The scheduler tracks dependencies and assigns ready tasks to available workers. Workers execute tasks and report completion. If a worker fails before finishing, the unfinished task can be reassigned. We are not building a full video-sharing platform, authentication, billing, or production-quality video-processing algorithms."

**Jobs.** A client submits a JSON manifest that lists the tasks of a DAG and their parents.
- Operations come from a fixed allowlist.
- A job has at most 128 tasks and 512 edges.
- Every task declares at least one output.

**Scheduler.** One Java 21 process.
- It validates jobs and makes a task READY when all its parents have succeeded.
- It assigns READY tasks in FIFO order and decides which results to accept.
- State is in memory, under one lock.

**Workers.** Java processes that poll the scheduler over HTTP/JSON and run one task at a time. For each task a worker:
1. acknowledges the assignment;
2. fetches and verifies its inputs;
3. runs the operation;
4. uploads its outputs;
5. reports.

Heartbeats keep the assignment alive. Workers need no inbound port.

**Artifact store.** One Java process that stores immutable, content-addressed objects. Clients and workers exchange all data through it, and the scheduler verifies reported outputs there.

**Video workload.**
1. `inspect` runs first.
2. Two transcodes, a thumbnail and a fixture-subtitle copy then run in parallel.
3. `publish` writes an output manifest.

This is a reproducible test workload, not a production media service.

**Memory.** The scheduler keeps each run's decision history in memory so tests can check it. This bounds the length of a run:
- MS5 measured about 12 KB of heap per task, mostly the event log.
- The scheduler image runs with a 256 MB heap, enough for about 20,000 tasks per scheduler run.
- At 8,000 tasks the measured peak RSS was 315 MB, within the 512 MiB service limit.

**Out of scope.**
- Scheduler replication, durable state and failover.
- Artifact-store recovery and replication.
- Authentication, authorization, quotas, a web interface, priorities, deadlines, user-initiated cancellation, real speech recognition and production media processing.

Workers are assumed honest. A task may be executed more than once, by a retry or, in MS5, by a deliberate backup copy, but at most one completion is accepted. External side effects are therefore not exactly-once. Operations must be idempotent or write only under their own attempt prefix, as all of ours do.

## 2. System model

**Messages.** Requests and replies may be lost, delayed, duplicated or reordered. We assume fair-loss links: repeated retries eventually get through. Every state-changing request carries identifiers, so a repeat is recognized and answered from a saved receipt rather than applied twice.

**Workers.** A worker may crash, restart, pause, run slowly or lose contact. A restarted worker joins with a new session and cannot reuse its old attempts.

**Scheduler.** The scheduler is assumed to stay up during a job. A restart begins a new, empty run, and requests from the old run get `409 STALE_RUN`.

**Artifact store.** The store is assumed available and correct, and published objects never change. No property relies on synchronized clocks: every lease and timing decision uses the scheduler's monotonic clock.

**Identity and fencing.** Every attempt is identified by (run, job, task, attempt number, worker session). Attempt numbers count per task: the n-th assignment of a task gets attempt number n, whatever ended the previous attempt. The full identity is checked on every start, heartbeat, report and stop confirmation, so the attempt number acts as a fencing token for that task. Two different tasks may both be at attempt 1. A test must compare job and task, not the attempt number alone.

**Leases.**
- **Grant.** The lease starts when the scheduler **assigns** the attempt, that is, when it answers the claim.
- **Renewal.** The accepted start and each heartbeat renew it. `LEASE_TIMEOUT_MS` defaults to 5000 ms.
- **Worker timing.** Workers read the lease from `/v1/health` and must call `start` promptly after the claim. Our worker does so before fetching inputs. Workers send a heartbeat every `lease/5`, measured from the end of the previous heartbeat.
- **Expiry.** An attempt expires when `LEASE_TIMEOUT_MS` passes with no accepted renewal. The scheduler checks expiry at the start of every command and in a background scan every `LEASE_SCAN_MS`.

**Choosing a lease.** The lease must exceed twice the longest renewal gap expected in the deployment, where the gap is the heartbeat interval plus the heartbeat round trip. Team 1 suggested a 2× rule. Under Team 1's scale of load (8,000 tasks, 160 clients), the measured worst gap at 5 s was 0.38 of the lease, while at 1 s it reached the whole lease and leases were lost. We support 5 s. 2 s is used only in lightly loaded tests, and 1 s is not supported under load.

## 3. Safety

Original MS1 statement:

"A task will not be marked complete unless successful completion is reported, and a task will not run before its required dependencies finish. Retried tasks will not be recorded as multiple successful completions. These claims are violated if an unfinished task is marked complete, a task runs before its dependencies, or one logical task is recorded as completed multiple times."

These properties must hold under the fault model in Section 5, including when attempts expire, fail or race a backup.

### S1. Completion requires an accepted success report

**The rule.** The scheduler marks a task SUCCEEDED only when it accepts a SUCCESS report from a **live** copy of that task. A copy is live when it holds an unexpired lease and has not been cancelled or failed. Acceptance requires two things:
- the copy's start was acknowledged;
- every declared output exists in the artifact store under that attempt's own key prefix, with the reported length, SHA-256 and media type.

Silence, expiry, an uploaded object or another copy's object are not enough.

**Integrity, not content.** The scheduler verifies integrity, not content. A zero-length object is valid if its descriptor matches. Whether an output is a correct result of the operation is the operation's and the worker's obligation.

**Rejections.**
- An expired copy gets `409 LEASE_EXPIRED`, for SUCCESS and FAILURE alike.
- A copy that lost a race gets `409 ATTEMPT_CANCELLED`.
- Malformed or foreign output descriptors get `400` (`413` for oversize). None of these changes state.

**Violations.**
- `task_succeeded` without such a report.
- Success accepted after the copy's `lease_expired`, `attempt_cancelled` or `task_failed`.
- Acceptance of an object outside the reporting attempt's prefix.

### S2. Dependencies complete before execution

**Assignment.** The scheduler assigns a task, original or backup, only after each parent has an accepted success.

**Release.** The command that accepts a parent's success also records `dependency_satisfied` for each child. In the same atomic step it makes READY any child whose last parent this was, before the reply is sent. No separate propagation scan exists.

**Binding.** A child's assignment binds each input to the exact descriptor of the parent's accepted output: key, length, SHA-256 and media type. The binding is recorded in `task_assigned` and in the snapshot.

**The worker's side.**
- `start` is idempotent per attempt: a repeat returns the saved receipt.
- A worker begins the operation only after its start is acknowledged.
- It verifies each input against its descriptor before use.

That an honest worker computes from those bytes is a worker obligation.

**Violations.**
- An assignment before a parent's `task_succeeded`.
- A `worker_operation_started` without a matching acknowledged start.
- A child bound to any object other than the parent's accepted output.

### S3. One accepted completion per task

**At most two live copies.** For each logical task `(job_id, task_id)` the scheduler recognizes at most two live copies at once, and only in one form:
- an ORIGINAL;
- plus one BACKUP, explicitly marked `backup_of_attempt_no` and assigned to a **different** worker session while the original is live and RUNNING.

Outside speculation there is at most one live copy, as in MS3.

**At most one success.**
- The first valid SUCCESS report accepted wins, atomically, in one command:
  - its outputs become the task's accepted outputs;
  - every other live copy becomes CANCELLED;
  - the children are released once.
- An exact replay of an accepted report returns the saved receipt (`200`, same `scheduler_event_seq` and disposition) and records `completion_duplicate`.
- A replay of a stored failure receipt is also only a replay: it does not requeue the task a second time.
- Messages from superseded, cancelled, failed or expired copies cannot change accepted state.
- A job completes once, after all its tasks succeed.

**Violations.**
- Two accepted successes.
- A second live copy that is not a marked backup on a different session.
- A third live copy.
- Two winners.
- A child bound to a losing copy's objects.
- `job_completed` before all task successes.

Physical execution may still repeat: an expired worker may keep running, and a backup runs the same operation. Their files use other attempt prefixes and can never be accepted.

**Checking histories.** Tests export scheduler and worker histories for `check_history`. Saved evidence can be checked with `python -m tests.harness.check_evidence <dir>`. MS3 histories, which have no roles, are checked exactly as before.

### Stopping a losing copy

When a copy is cancelled:
- Its next heartbeat gets `200 {"disposition":"STOP"}`, on that heartbeat and on every later one.
- Its start or report gets `409 ATTEMPT_CANCELLED`. This holds even if the stop was never delivered, so a late report is rejected either way.
- A worker that receives STOP interrupts the operation, terminates any child process, sends no report, and confirms with `POST /v1/attempts/stopped` (idempotent). The confirmation is recorded as `worker_stop_confirmed`.

A stop is delivered within one heartbeat interval of the win. The scheduler never waits for a stop before accepting the winner or releasing children.

## 4. Liveness

Original MS1 statement:

"If workers remain available, every ready task will eventually be assigned and either complete or be retried after failure. If a worker fails while executing a task, that unfinished task will eventually become available for reassignment. This claim is violated if an unfinished task remains permanently stuck."

Both properties rely on the availability and timing assumptions in Section 2.

### L1. Ready tasks make progress

**Assignment order.** While a worker can reach the scheduler and store, READY tasks are assigned in FIFO order of `ready_seq`:
- A job's root tasks enter the queue when the job is accepted.
- A requeued task enters at the tail.
- Children released by one acceptance enter in ascending `task_id` order.

**How an attempt ends.** Each attempt eventually succeeds, reports a failure, loses its lease, or is cancelled because its peer won.
- Operations that exceed `OPERATION_TIMEOUT_MS` (worker-side, 30 s by default) are interrupted by the worker and reported as a retryable `OPERATION_TIMEOUT` failure. The scheduler has no separate operation timer.
- A slow worker that keeps renewing keeps its task.

**Speculation (MS5, when enabled).**
- **Trigger.** A RUNNING copy that has run longer than its threshold triggers one backup request. The threshold is:
  - `SPECULATION_MULTIPLIER` × the median run time of recent accepted copies of comparable tasks (same operation, `delay_ms` and `height`);
  - or `SPECULATION_FALLBACK_MS` with fewer than `SPECULATION_MIN_SAMPLES` samples;
  - never below `SPECULATION_MIN_MS`.
- **Assignment.** A backup is assigned only when:
  - the ready queue is empty;
  - fewer than `SPECULATION_MAX_BACKUPS` backups are live;
  - the claimer is a different session not suspected slow.

  So backups never delay ready work.
- **Slow sessions.** A session is suspected slow after two or more observed runs whose moving-average run time relative to the median is at least the multiplier. Slowness is inferred: the scheduler never reads a worker's slowdown setting. A suspected-slow session takes a READY task only after it has waited `SPECULATION_SLOW_GRACE_MS`.

**Violations.**
- A READY task left unassigned while a worker polls.
- An attempt that never ends under these conditions.

### L2. Failed work is detected and redone

**A worker that goes silent.** A worker that crashes, pauses or stops renewing loses its copy when the lease expires.
- If the task's other copy is still live, the task stays with it: no requeue, and the backup may be re-requested.
- Otherwise the task is requeued at the tail and the next claim gets it with a higher attempt number.

**A reported failure** is handled by `retryable` and by peers:
- **Retryable** (the default, `retryable` absent or `true`): the copy fails. If no peer is live, the task is requeued. With `MAX_TASK_FAILURES=n` (default 0, no cap), the n-th retryable failure fails the task.
- **Permanent** (`retryable: false`): if a peer copy is live it may still win. Otherwise:
  - the task becomes FAILED;
  - the job becomes FAILED (`job_failed`, reason `PERMANENT_FAILURE` or `RETRY_LIMIT`);
  - every blocked descendant becomes CANCELLED (`task_cancelled`, reason `ANCESTOR_FAILED`).
- **States.** A job's `state` is always one of `ACCEPTED`, `RUNNING`, `SUCCEEDED` or `FAILED`. Tasks carry `failure_count` and `permanent_failure`.

**Violation.** An unfinished task permanently held by a failed worker.

**When progress is not guaranteed.**
- Every worker is unavailable.
- A partition is permanent.
- The scheduler is down.
- A link delivers renewals but loses every report (fair loss violated).

A retryable failure that recurs forever retries forever unless `MAX_TASK_FAILURES` is set. A live worker can lose its lease if its renewals are delayed past the lease; Section 2 explains how to choose the lease.

## 5. Fault model

Original MS1 statement:

"The system will handle worker crashes, worker restarts, temporary worker unavailability, and delayed or lost communication. Byzantine or malicious worker behavior is outside the scope of the project. These failures will be tested by stopping workers and introducing communication problems during active jobs."

**Covered faults.** Worker crashes, restarts, pauses, slow execution (including a worker that runs every operation 5× slower but heartbeats normally), and temporary worker-to-scheduler communication problems.
- Crash tests stop workers after the claim, during execution, after upload and after reporting.
- Lost, delayed, duplicated and reordered messages are injected by a per-worker proxy. Workers retry with the same identifiers and receive saved receipts.
- A client may resubmit the same job ID with an identical manifest. Reusing the ID with different contents gets `409`.

**How faults are injected.**
- Locally: SIGKILL, SIGSTOP/SIGCONT and Docker kill/pause.
- On the course cluster: forced Pod deletion. Kubernetes has no pause, so cluster tests that need silence delete the Pod instead.
- Also: test-only worker stall points, the slowdown setting and the message proxy.

The injected fault is recorded next to each history, so evidence can tell a crash from a pause or a partition even though the scheduler cannot (all three produce `lease_expired`).

**Not covered by the recovery guarantee.**
- Scheduler crashes or restarts. A new run starts empty, and old-run requests get `409 STALE_RUN`.
- Artifact-store crashes or data loss. A temporary outage gives `503` with nothing accepted, and reports that cannot be verified may be retried.
- Partitions involving the artifact store.
- Malicious workers or clients: forged identities, false computations, clock tampering, or filling the store with unauthenticated uploads up to its cap.

## 6. Performance

Original MS1 statement:

"We will measure job completion time, task throughput, scheduling latency, and recovery time after worker failures. Performance will be evaluated by submitting increasing numbers of concurrent DAG-based jobs under normal operation and while intentionally introducing worker failures."

**Metrics.** All of these are measured on the scheduler's clock and exported in snapshots and events.
- **Job completion time:** acceptance to completion (`completed_elapsed_ns − accepted_elapsed_ns`).
- **Throughput:** accepted task successes per second.
- **Scheduling latency:** READY to ASSIGNED.
- **Recovery time:** the lost copy's last accepted renewal (`last_alive_elapsed_ns`) to the new copy's assignment (`assigned_elapsed_ns`).

`GET /v1/metrics` reports counters, gauges and p50/p95/p99 summaries computed from bounded windows (the last 10,000 samples). The copy taken under the lock is bounded, and percentiles are computed outside it. The cost of a metrics request no longer grows with history.

### P-REC. Bounded recovery with an idle worker

**The bound.** An attempt must not expire before `LEASE_TIMEOUT_MS` has passed since its last accepted renewal. With an idle worker polling, reassignment must happen within `LEASE_TIMEOUT_MS + 2 s` of that renewal, measured with both timestamps above.

**Why it holds.** Expiry is applied on every command, so an idle worker's claim detects an overdue lease even if the background scan runs late. `LEASE_SCAN_MS` is a nominal timer interval, not a real-time bound.

**Exclusions.** The bound does not cover scheduler pauses (the process not being scheduled), arbitrary network delay, or the case with no idle worker, where queueing adds delay.

### P-TWIST. Job-completion tail with one slow worker (MS5)

**The target.** With ten one-slot workers, of which one runs every operation 5× slower while heartbeating normally, the p99 of job completion time may be at most 1.25 times the p99 of the same workload on ten healthy workers.

**Method.**
- **Fleets.** Same workload, same offered load, same resources, same speculation settings. Fresh services for each fleet.
- **Workload.** A seeded open-loop mix of chains and fork/joins.
- **Trials.** Three paired trials of 100 measured jobs per fleet, in alternating order.
- **p99.** Nearest-rank (rank ⌈0.99·n⌉, from 1). The ratio is compared before rounding.
- **Validity.** Any missing, failed, duplicated or timed-out job invalidates the comparison. A calibration run with speculation off must confirm the slowdown. The slow worker must be shown to receive work.

The test and the measured result are in [test-matrix.md](test-matrix.md) and the report.

**Saturation.** At Team 1's scale (8,000 tasks, 150 protocol clients plus 10 metrics pollers, 2 s tasks) one local run finished in 110–113 s against a 108 s ideal. There is no admission control: work beyond capacity waits in the FIFO queue, up to the memory bound in Section 1.

## 7. Configuration that changes behavior

| Setting | Where | Default | Meaning |
|---|---|---|---|
| `LEASE_TIMEOUT_MS` | scheduler | 5000 | Longest time without a renewal; see Section 2 for choosing it |
| `LEASE_SCAN_MS` | scheduler | 100 | Background expiry and straggler scan |
| `SPECULATION_ENABLED` | scheduler | false | Backups on or off (MS3 behavior when off) |
| `SPECULATION_MULTIPLIER` | scheduler | 1.5 | Threshold = multiplier × median comparable run time |
| `SPECULATION_MIN_SAMPLES` | scheduler | 3 | Samples needed before the median is used |
| `SPECULATION_FALLBACK_MS` | scheduler | 2000 | Threshold without history |
| `SPECULATION_MIN_MS` | scheduler | 200 | Floor for any threshold |
| `SPECULATION_MAX_BACKUPS` | scheduler | 2 | Live backups at once |
| `SPECULATION_SLOW_GRACE_MS` | scheduler | 300 | How long a READY task waits before a suspected-slow session may take it (0 = off) |
| `MAX_TASK_FAILURES` | scheduler | 0 | Cap on retryable failures per task (0 = no cap) |
| `RECLAIM_OBJECTS` | scheduler | false | Delete objects of copies that can never be accepted |
| `MAX_STORE_BYTES` | store | 0 | Cap on stored plus in-flight bytes (0 = no cap); `507 STORE_FULL` beyond it |
| `HEARTBEAT_INTERVAL_MS` | worker | lease/5 | Heartbeat spacing |
| `POLL_INTERVAL_MS` | worker | 100 | Idle claim interval |
| `OPERATION_TIMEOUT_MS` | worker | 30000 | Worker-side operation timeout |
| `WORKER_SLOWDOWN` | worker | 1 | Experiment only: each operation takes this many times as long; heartbeats are unaffected |
| `ENABLE_TEST_HOOKS` | worker | false | Test-only stall and failure controls |

**Effective settings.** The scheduler reports its effective settings in `GET /v1/health` (`settings`, `scan_interval_ms`), and the test fixture records them with each run.

**Settings used in the runs.** MS5 tests and the benchmark run with `SPECULATION_ENABLED=true`. The storage cases also use `RECLAIM_OBJECTS=true` and a private `MAX_STORE_BYTES`. The images default to MS3 behavior, so MS3 tests are unchanged.

## 8. Storage

**Objects.** Objects are immutable and verified by SHA-256 on upload and download.
- Source inputs live under `inputs/…`.
- Attempt outputs live under `runs/<run>/jobs/<job>/tasks/<task>/attempts/<n>/…`.

**Leases are not checked by the store.** The store does not consult scheduler state, so a stale worker can still upload under its own old prefix. Such an object can never be accepted or consumed, because consumers receive only the descriptors of accepted outputs.

**Reclaim.** With `RECLAIM_OBJECTS=true` the scheduler deletes the declared outputs of cancelled, expired and failed copies. It deletes them again after a stop is confirmed. It never deletes accepted outputs or inputs, and the store refuses `DELETE` outside `runs/` (`403`).

**Cap.** With `MAX_STORE_BYTES` the store refuses an upload that would exceed the cap with `507 STORE_FULL`, stating the bytes requested and available, before storing anything.

**Limits.** Objects uploaded after the last reclaim pass remain until removed by an operator. `inputs/` objects are never removed automatically.

## 9. Resources and replication

**Local suite.** `make test` builds and runs the JUnit tests and every pytest suite in a Linux container. The host needs Docker, `make` and a POSIX shell. Expected skips are listed in the README.

**Services.** Each service is limited to one CPU and 512 MiB. The scheduler image uses a 256 MB heap; the store and workers use 128 MB.

**Course cluster.** The deployment and the `core` and `benchmark` suites are described in `deploy/hokea/README.md`.

**Workloads.** The repository contains:
- a five-task arithmetic DAG (result 22);
- a six-task benchmark DAG (result 9);
- the seeded chain and fork/join generator for the MS5 benchmark;
- a reproducible ten-second 1280×720 synthetic video with fixture subtitles.

## 10. Changes since MS3

- **S1** now names the live-copy condition, integrity-versus-content checking, and the rejection codes (`LEASE_EXPIRED` for both report types, `ATTEMPT_CANCELLED`, `400`/`413`).
- **S2** states atomic child release (no propagation scan), exact input binding and `start` idempotency.
- **S3** allows two explicitly related copies with one accepted success, defines the winner and the stop, and keeps the distinction between repeated execution and a single accepted result.
- **L1** adds speculation, the ready-order tie-break and the worker-side operation timeout.
- **L2** adds surviving copies, permanent failure, the optional retry cap and terminal job states.
- **Section 2** defines identity and fencing per task, when the lease starts, and how to choose a lease.
- **P-REC** states that both timestamps are scheduler timestamps and that expiry is checked on every command.
- **P-TWIST** is new.
- **Metrics** are bounded and computed outside the lock.
- **The store** is capped and reclaims non-accepted copies.
- **The scheduler heap** is 256 MB.

These changes respond to the plot twist and to Team 1's report; see [ms5-red-team.md](ms5-red-team.md).
