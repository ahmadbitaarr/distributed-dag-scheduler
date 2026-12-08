# Distributed DAG Task Scheduler (CS4094, MS5)

We built this scheduler to run DAGs of video-processing tasks:
- One scheduler tracks dependencies and assigns ready work to workers that poll it.
- Workers exchange inputs and outputs through an immutable artifact store.
- MS3 added leases, so a crashed or silent worker's task is reassigned.

MS5 adds four things:
- **Speculative backups.** When a task runs far longer than comparable tasks, a second copy starts on another worker. The first valid success wins, and the losing copy is told to stop.
- **Terminal failures.** A permanent failure ends the job.
- **Bounded metrics and storage.**
- **Responses to every finding of Team 1's red-team report.**

## Start here

| Read this | For |
|---|---|
| [docs/ms5-report.md](docs/ms5-report.md) | The MS5 report: design, plot twist and p99 result, Team 1 responses, limitations |
| [docs/specification.md](docs/specification.md) | What the system guarantees and how each claim could be falsified |
| [docs/test-matrix.md](docs/test-matrix.md) | Which test and which run support each claim |
| [docs/ms5-red-team.md](docs/ms5-red-team.md) | Team 1's findings, one by one, with our response and evidence |
| [docs/api.md](docs/api.md), [docs/evidence.md](docs/evidence.md) | Wire contract; event schema and the history checker |
| [results/ms5/](results/ms5/) | The MS5 runs: local suite, course cluster, benchmark |

## Repository layout

| Path | Contents |
|---|---|
| `protocol/` | Java: wire types, manifest validation, artifact client (shared by all services) |
| `scheduler/` | Java: the scheduler (`SchedulerCore` holds every decision; `SchedulerMain` holds HTTP and the background scan) |
| `artifact-store/` | Java: the object store |
| `worker/` | Java: the worker (claim, start, heartbeat, run, upload, report; stops on STOP) |
| `client/` | Java: a command-line client (upload, submit, status, fetch) |
| `tests/harness/` | Python: deployment adapters (native processes, Docker Compose, course Hokea), message-fault proxy, history checker |
| `tests/unit/` | Checker and packaging tests, plus sample MS5 race histories |
| `tests/integration/` | Service-backed tests: API, workloads, MS5 races (`test_ms5_*`), Team 1 rechecks (`test_ms5_team1.py`) |
| `tests/faults/` | Crash, pause, restart, message-loss, partition and chaos tests |
| `tests/benchmark/`, `benchmarks/` | The MS5 p99 benchmark (`test_ms5_p99.py`, `ms5_p99.py`) and the MS2/MS3 benchmarks |
| `deploy/` | Compose file, test-harness container, Hokea packaging |
| `workloads/` | The functional DAG and the synthetic video |
| `docs/`, `results/` | Documents and committed evidence; MS2/MS3 material is kept unchanged as a record |

## Quick start: the whole local suite in one command

You need Docker with the Compose plugin, `make` and a POSIX shell. The Linux harness container supplies Java and Python.

```bash
git clone https://github.com/ahmadbitaarr/distributed-dag-scheduler.git
cd distributed-dag-scheduler
make test
```

**What `make test` does.**
1. Builds the harness and compiles the modules.
2. Runs 109 JUnit tests.
3. Runs every pytest suite against real scheduler, store and worker processes.

**Expected result.**
- pytest: 142 passed and 2 skipped, with no failures (our run at `6d2a506`: `results/ms5/local-make-test/`).
- The two skips are `tests/unit/test_hokea_adapter.py` cases that need the course `hokea` package. They run on the cluster.
- No failure is expected (`MS2_REQUIRE_XFAIL=0`).
- Evidence for each test goes to `results/latest-tests/<run>/<test>/`.
- Allow about 15 minutes.

**On Windows, use Git Bash.**
- Set `git config --global core.longpaths true` before cloning.
- `sh deploy/harness/run.sh` is the same as `make test`. If Docker cannot mount the `/c/...` path that Git Bash produces, run it from WSL instead.
- If image pulls fail with a DNS error inside WSL2, as Team 1 saw, Docker Desktop with the Hyper-V or WSL backend and working DNS is needed. The project itself needs no change.
- One transient Java client line, `connection closed before all data received`, may appear while the stack starts. It is harmless.

## Commands

| Command | What it does |
|---|---|
| `make test` | Everything: JUnit plus all pytest suites, in the Linux harness container |
| `make faults` | Only the fault-injection tests |
| `make build` | `mvn -B verify` on the host (needs JDK 21 and Maven 3.9) |
| `make up` / `make demo` / `make down` | Start the services with Compose; run the functional and video demos; stop |
| `make bench`, `make bench-recovery` | The MS2/MS3 benchmarks (see the MS3 report) |

To run one file inside the harness container:

```bash
sh deploy/harness/run.sh sh -c 'mvn -B -q package -DskipTests && pytest -q tests/integration/test_ms5_protocol.py'
```

## Running on the course cluster (Hokea)

The `core` suite contains every correctness test that can run through Kubernetes. It leaves out:
- per-link message faults and SIGSTOP pauses (Kubernetes has neither);
- scheduler restarts;
- the 1.5 MB video fixture, which exceeds the runner's 900 KB payload.

The `benchmark` suite is the MS5 p99 experiment. From a Linux or WSL shell with your course kubeconfig and the Hokea CLI:

```bash
IMAGES="--scheduler-image ghcr.io/hasanlm23123/dag-scheduler@sha256:9e7e5e8001497ecf8da89cf75f2f39bc02a7940af67b2ab8e1c95bf3445671b3 \
  --artifact-store-image ghcr.io/hasanlm23123/dag-artifact-store@sha256:d5e7071328046dbb80cef2d23c79fefb0048b6cae3a34f4cb2b31f3e7e04d53c \
  --worker-image ghcr.io/hasanlm23123/dag-worker@sha256:9d6fdf8737f8e966abef7552ecef046766de45f1b1f7ae5f3fa40451361aded9"
python3 deploy/hokea/package_runner.py --suite core --out /tmp/ms5-core --source-revision "$(git rev-parse HEAD)" $IMAGES
cd /tmp/ms5-core && hokea test --namespace team-NN -v           # evidence is copied back to ./runs/
python3 deploy/hokea/package_runner.py --suite benchmark --out /tmp/ms5-p99 --source-revision "$(git rev-parse HEAD)" $IMAGES
cd /tmp/ms5-p99 && hokea test --namespace team-NN -v            # add --env MS5_P99_JOBS=20 --env MS5_P99_TRIALS=1 to the packaging step for a pilot
```

- The images are public and were built from the service code at `10e0d0e`. Later revisions change only tests, the benchmark, the cluster packaging and documents.
- `--suite ms3` rebuilds the MS3 four-test package.
- Our runs are in `results/ms5/hokea-core/` and `results/ms5/hokea-p99/`.
- Adapter details are in [deploy/hokea/README.md](deploy/hokea/README.md).

## Writing a test

A service-backed test takes the `system` fixture (`tests/conftest.py`). The fixture starts a fresh store and scheduler on the selected backend and gives you:

| You get | What it is |
|---|---|
| `system.api` | A small HTTP client: `submit`, `status`, `complete`, `claim`, `start`, `heartbeat`, `report`, `put`, `get`, `events` |
| `system.start_worker(env)` | Starts a real worker with extra environment, such as `WORKER_SLOWDOWN=5` or test hooks |
| `system.kill_worker(name)`, `system.pause_worker(name)` | Inject faults (pause is native and Compose only) |
| `system.worker_events(name)` | The worker's structured log |

Build manifests with `tests.harness.api.manifest`, `task` and `binding`. Always identify a claimed task by its `job_id` and `task_id`, not by queue position. End with `check_history(manifest, snapshot, events, worker_events)`, which raises on any safety violation.

To change scheduler settings for one test, set them in the environment before the fixture starts. `tests/integration/test_ms5_team1.py` shows the pattern with its `configured` fixture. The Hokea adapter forwards these settings to the cluster services. Each test's directory also records the scheduler's effective settings (`scheduler-health.json`).

To check saved evidence without starting anything (standard-library Python only):

```bash
python3 -m tests.harness.check_evidence results/latest-tests/<run>/*/
```

## How the components work together

```
 client ──submit/status──▶  SCHEDULER (one process, one lock, in-memory state, leases, backups)
   │                          ▲   claim / start / heartbeat / report / stopped (workers pull)
   │ upload/fetch             │
   ▼                        WORKERS (one task each; heartbeat every lease/5; stop on STOP)
 ARTIFACT STORE ◀──get inputs / put outputs (immutable, SHA-256 verified, per-attempt keys, capped)
```

**Task states.**
- The normal path is BLOCKED → READY → ASSIGNED → RUNNING → SUCCEEDED.
- A retryable failure or an expired lease sends the task back to READY, at the end of the FIFO queue, unless the task's other copy is still live.
- A permanent failure ends in FAILED, and the job's blocked descendants become CANCELLED.

**Copies.** A slow RUNNING task may get one BACKUP on another worker. The first accepted success wins, and the other copy becomes CANCELLED: its heartbeats get `STOP` and its reports get `409 ATTEMPT_CANCELLED`.

**Ownership** is `(scheduler_run_id, job_id, task_id, attempt_no, worker_session_id)`. Attempt numbers count per task. Outputs live under `runs/<run>/jobs/<job>/tasks/<task>/attempts/<n>/`.

## Running the services yourself

```bash
mvn -B verify                                   # JDK 21 + Maven 3.9; produces <module>/target/<module>-0.2.0.jar
PORT=8081 DATA_DIR=.runtime/objects java -jar artifact-store/target/artifact-store-0.2.0.jar
PORT=8080 ARTIFACT_BASE_URL=http://localhost:8081 SPECULATION_ENABLED=true java -jar scheduler/target/scheduler-0.2.0.jar
SCHEDULER_URL=http://localhost:8080 ARTIFACT_BASE_URL=http://localhost:8081 java -jar worker/target/worker-0.2.0.jar   # one per worker
java -jar client/target/client-0.2.0.jar <upload|submit|status|fetch> ...
```

**Example job.**
1. Run `java -jar client/target/client-0.2.0.jar submit workloads/functional/functional.json`.
2. Run `status 00000000-0000-4000-8000-000000000001` until it shows `SUCCEEDED`.
3. Run `fetch '<outputs.result.key>' out.txt`. The file contains `result=22`.

Every setting, with defaults, is in [specification §7](docs/specification.md#7-configuration-that-changes-behavior). Speculation, the retry cap, object reclaim and the store cap are all **off by default**, so an MS3 deployment behaves exactly as before.

## Workloads

- `workloads/functional/`: the five-task DAG A=3 → B=7, C=15 → D=22 → `result=22`.
- `workloads/video/`: a byte-reproducible 10 s 1280×720 synthetic clip and fixture subtitles. DAG: inspect → 720p / 360p / thumbnail / subtitles → publish.
- `benchmarks/ms5_p99.py`: the seeded open-loop mix of chains and fork/joins used for the MS5 p99 benchmark.

The MS2 architecture, roadmap and handoffs and the MS3 reports stay unchanged under `docs/` as a record. `docs/handoffs/`, `docs/HANDOFF.md`, `docs/PROGRESS.md` and `docs/OPEN_ISSUES.md` are working notes, not reviewed documentation.
