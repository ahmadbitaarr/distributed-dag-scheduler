# Team 1 §4.5.5: lease renewal and progress at 1 s and 5 s leases under bounded load

Labib, December 7. This is a local measurement on WSL (Linux, 12 CPUs, JDK 21.0.5), run off shared infrastructure as the plan requires. It is not a Hokea run.

## What was compared

- **Code:** `6cf42a9` (MS3, metrics scan inside the scheduler lock) against `e71187b` (MS5 branch, bounded metrics copied under the lock and computed outside it). Speculation was off, which is the default.
- **Lease:** 1 s and 5 s. Heartbeats run every lease/5, as in the real worker.
- **Scheduler heap:** 128 MB, the image default at both commits, plus 256 MB and 512 MB for diagnosis. The 1-CPU limit was the same in every run (`-XX:ActiveProcessorCount=1`).

## Load

The load matches Team 1's scale: 8,000 tasks and 160 clients. Team 1's exact client mix is not in our files, so this is the bounded mix used:

- 80 jobs of 100 tasks each: one root, then 99 children that depend on it.
- Every task runs for 2 s (`delay_ms=2000`).
- 150 worker clients run the real protocol over HTTP: claim, start, heartbeat, upload to the store, then report.
- 10 observer clients poll `GET /v1/metrics` every 100 ms.

The ideal wall time is 108 s, because the run is bound by task time.

## How to read the numbers

- **Leases expired:** the scheduler's `lease_expired` events.
- **Renewal gap:** the time between successive accepted renewals of one attempt (start, heartbeats, report), measured by the client.
- **503 OVERLOADED:** the existing MS3 load shedding, which allows 16 requests in progress at once. Retried requests lose no work: a session that re-claims gets its own attempt back.

## Results

One trial per configuration. The raw data is in `runs/<name>/`.

| run | code | heap | lease | all 8,000 done | wall s | leases expired | renewal gap p99 / max ms | max gap ÷ lease | heartbeat RTT p50 / p99 / max ms | metrics RTT p50 / p99 / max ms | 503 OVERLOADED | OOM lines | live heap after full GC MB | peak RSS MB |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| t1-old-5s | 6cf42a9 | 128m | 5 s | yes | 112.7 | 0 | 1070 / 1916 | 0.38 | 0.8 / 16.4 / 103 | 1.7 / 77.6 / 218 | 163 | 0 | | |
| t1-new-5s | e71187b | 128m | 5 s | yes | 111.1 | 0 | 1139 / 1541 | 0.31 | 0.9 / 77.1 / 141 | 1.4 / 104.2 / 191 | 0 | 5 | | |
| t1-old-1s | 6cf42a9 | 128m | 1 s | yes | 111.9 | 0 | 264 / 531 | 0.53 | 0.8 / 69.9 / 193 | 1.5 / 84.2 / 172 | 258 | 0 | | |
| t1-new-1s | e71187b | 128m | 1 s | yes | 113.4 | 3 | 306 / 615 | 0.61 | 0.8 / 101.3 / 183 | 1.3 / 113.0 / 203 | 169 | 8 | | |
| h256-old-5s | 6cf42a9 | 256m | 5 s | yes | 110.5 | 0 | 1083 / 1511 | 0.30 | 0.9 / 6.1 / 77 | 1.6 / 29.3 / 219 | 0 | 0 | 106 | 279 |
| h256-new-5s | e71187b | 256m | 5 s | yes | 110.0 | 0 | 1053 / 1426 | 0.29 | 0.8 / 4.4 / 95 | 1.3 / 23.1 / 176 | 1 | 0 | 88 | 311 |
| h256-old-1s | 6cf42a9 | 256m | 1 s | yes | 110.9 | 1 | 227 / 1010 | 1.01 | 0.9 / 26.5 / 329 | 1.9 / 54.3 / 308 | 0 | 0 | 99 | 268 |
| h256-new-1s | e71187b | 256m | 1 s | yes | 110.8 | 0 | 236 / 827 | 0.83 | 0.9 / 29.6 / 194 | 1.4 / 45.5 / 205 | 25 | 0 | 92 | 315 |
| mem-old | 6cf42a9 | 512m | 5 s | yes | 110.4 | 0 | 1087 / 1479 | 0.30 | 0.8 / 6.1 / 48 | 1.5 / 29.3 / 220 | 6 | 0 | 98 | |
| mem-new | e71187b | 512m | 5 s | yes | 109.7 | 0 | 1044 / 1346 | 0.27 | 0.8 / 4.0 / 31 | 1.2 / 14.8 / 152 | 1 | 0 | 95 | |

## Findings

1. **Moving the metrics work out of the lock helps.** With enough heap and a 5 s lease, metrics p99 fell from 29.3 ms to 23.1 ms at 256 MB and from 29.3 ms to 14.8 ms at 512 MB. Heartbeat p99 fell from 6.1 ms to 4.4 ms and 4.0 ms.

2. **Progress does not depend on the lease at this load.** Every run finished all 8,000 tasks in 110–113 s against the 108 s ideal (71–73 tasks/s).

3. **A 5 s lease keeps a wide margin; 1 s does not.**
   - At 5 s: no expiries in any of the 5 runs, and the longest renewal gap was at most 0.38 of the lease. The worst gap was 1.9 s, which is 2.6× inside a 5 s lease, so Team 1's 2× rule holds.
   - At 1 s: the longest gap reached 0.53–1.01 of the lease, and 2 of 4 runs lost leases.
     - The old code at 256 MB lost one lease 7 s in, during the burst of 80 job submissions.
     - The new code at 128 MB lost three at the very end, under heap pressure (see finding 4).
   - On a one-CPU scheduler a single slow response can use up a 1 s lease. We keep 5 s.

4. **The scheduler keeps about 11–12 KB per task in memory, in both versions.** It is mostly the event log, which is retained for `/v1/events` and evidence export.
   - At the image's 128 MB heap, 8,000 tasks fills it.
   - The MS5 code's events are about 6% larger. In both of its 128 MB runs it threw `OutOfMemoryError` after the last job completed, while it was writing the final job snapshots. The GC pressure also raised its latencies in those runs.
   - **Change:** `scheduler/Dockerfile` now uses `-Xmx256m` (commit `10e0d0e`). At 256 MB every run finishes with no OOM, and the new scheduler's peak RSS is 315 MB, inside the 512 MiB service limit.
   - **Remaining limit:** memory still grows with tasks per scheduler run, roughly 20,000 tasks at 256 MB. A bounded or persisted event log would remove the limit; that is future work.

## Caveats

- There is one trial per configuration, and the load generator shares the machine with the services.
- The `t1-*` runs used the first version of `LoadGen.java`, which did not retry a 503 job submission. None of those runs received one, so their behaviour matches the current version.
- `mem-*` ran with GC logging and a class histogram at the end (`histogram.txt`, `heap.txt`).
- The full scheduler event logs are in a separate file, `MS5-4.5.5-raw-scheduler-logs.tar.gz` (22 MB). Each run here keeps `event-type-counts.txt` and `scheduler-log-excerpt.txt`, which holds the expiries, OOM lines and server errors.

## Reproduce

Build both commits, then put the scheduler and artifact-store jars in `~/b455/jars/{old,new}/`, together with a `COMMIT` file in each directory. The sha256 sums are in `jar-sha256.txt`. Then run:

```
./run-arm.sh <label> <old|new> <lease_ms> 150 10 80 100 2000 100
```

Set `XMX=256m` to change the heap, `GCLOG=1` for GC logging, and `HEAPDIAG=1` for the class histogram. To rebuild the table:

```
python3 summarize.py runs t1- h256- mem-
```
