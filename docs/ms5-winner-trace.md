# The winner trace, explained (for the MS6 presentation)

This is the race to show when explaining how MS5 handles a slow worker. It is a real run on the course cluster: commit `769aae6`, namespace `team-06`, evidence `results/ms5/hokea-core/runs/acceptance-hokea-20261208T052824-9061f796/test_a_backup_beats_a_slowed_worker_and_the_loser_is_stopped/`. The table is printed straight from the saved event log by `python3 -m tests.harness.race_trace <test directory>`.

## The setup in one sentence

Worker-1 runs every operation 5× slower but keeps heartbeating; worker-2 is normal. Task X writes a value, and its child Y adds 4 to whichever copy of X won.

## The timeline

Times are milliseconds after the scheduler accepted the job. `seq` is the scheduler's event number, so the order is exact.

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

## What to say, row by row

1. **0–240 ms.** The job is accepted and X goes to worker-1, the slowed worker. X sleeps 2 s, so on worker-1 it needs about 10 s.
2. **1,762 ms: speculation triggers.** X has run 1,524 ms, past the 1.5 s threshold (this test's fallback, because no comparable task has finished yet). The scheduler decides from run time alone; it never reads worker-1's slowdown setting. Worker-1 keeps heartbeating the whole time (its lease was renewed 6 times), so a lease would never expire: this is the case leases cannot fix.
3. **3,823 ms: the backup is assigned** to worker-2, on worker-2's very first claim (its Pod took about 3.8 s to start). It is attempt 2, marked `backup`, with its own lease and its own output prefix `…/X/attempts/2/`.
4. **6,334 ms: the backup's success is accepted.** In that one command, events 10–13: attempt 2 wins, attempt 1 is cancelled (`PEER_WON`), and Y is released. No other event can come between them, because the scheduler makes the whole decision under one lock.
5. **6,349 ms: Y is assigned and reads `X/2`**, the winner's object, named by key and SHA-256 in Y's input binding. Y succeeds and the job completes at 6.6 s, about 4 s sooner than waiting for worker-1.
6. **7,250 ms: worker-1 gets STOP** on its next heartbeat (heartbeats are every 1 s). It interrupts the operation, confirms within 3.2 ms with no child process left, and never reports. Had it reported, the answer would have been `409 ATTEMPT_CANCELLED`.

## Likely questions

- **How does the scheduler know worker-1 is slow?** It compares X's running time with the median of comparable tasks (same operation, delay and height). X has no history yet, so the fallback threshold is used. The scheduler never reads the worker's slowdown setting.
- **Why not just wait for the lease?** Worker-1 is alive and heartbeating, so its lease never expires. Lease recovery is for silent workers; speculation is for slow ones.
- **Could both copies win?** No. Acceptance is one command under the scheduler's lock. The first accepted success is the winner, and in that same command the other copy is cancelled and Y is bound to the winner's object key. A late success from the loser gets `409 ATTEMPT_CANCELLED`, and `test_two_valid_reports_race_and_exactly_one_is_accepted` races two reports at the same instant to check this.
- **What if the STOP is lost?** Safety does not need it. The loser's report and start are rejected whatever happens; the STOP only frees the slot early. STOP is repeated on every heartbeat until the worker confirms.
- **Can the original win instead?** Yes. In `test_the_original_wins_when_its_backup_is_slower_and_the_backup_is_stopped` the backup is the slow one, the original wins, and Y reads attempt 1's bytes.
- **Does the child ever see the losing bytes?** No. Each copy writes under its own attempt prefix (`…/X/attempts/1/` versus `…/X/attempts/2/`), and Y's input binding names the winner's key and SHA-256. The history checker fails a run in which a child reads a loser's object.
