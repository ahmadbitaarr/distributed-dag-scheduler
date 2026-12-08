"""MS5 runtime cases on real scheduler, artifact-store and worker processes.

Each test sets the scheduler's speculation settings through the environment, slows chosen workers
with the worker-only WORKER_SLOWDOWN setting (the scheduler never reads it), and ends with the same
checks: the expected copy won, the child read the winner's exact object, the loser was told to stop
and stopped, and the exported history passes check_history.

On a backend that deploys the services itself (Hokea), the scheduler must be started with
SPECULATION_ENABLED=true and the settings below; the tests read /v1/health and skip otherwise.

Timing. A worker is started only after the original copy is running, so its process (or Pod) start
time must fit inside the race window. The windows below are several seconds wide: an original that a
slowed worker runs for 10 s, or a fast original of 8 s against a 1 s threshold. Ahmad's container run
showed that a 2 s original can finish before the second worker is up, leaving no race at all.
"""
import pytest
from tests.harness.api import binding, check_history, manifest, request, task, wait_for

SECOND = 1_000_000_000
SLACK_NS = 2 * SECOND        # expiry scan + idle poll + scheduling jitter on a shared host

BASE = {"SPECULATION_ENABLED": "true", "SPECULATION_MULTIPLIER": "1.5", "SPECULATION_MIN_MS": "200",
        "SPECULATION_MIN_SAMPLES": "3", "SPECULATION_MAX_BACKUPS": "2"}


@pytest.fixture
def ms5(request, monkeypatch):
    """Start the system with speculation settings (env is inherited by the launched services)."""
    def start(**settings):
        for key, value in {**BASE, **{k: str(v) for k, v in settings.items()}}.items():
            monkeypatch.setenv(key, value)
        system = request.getfixturevalue("system")
        status, health = request_health(system)
        assert status == 200, health
        deployed = health.get("settings") or {}
        if not deployed.get("speculation_enabled"):
            pytest.skip("scheduler deployed without SPECULATION_ENABLED=true")
        return system
    return start


def request_health(system):
    return request(system.scheduler, "/v1/health")


def chain(delay, child_delay=100):
    """X writes 3; Y adds 4 to X's accepted output, so Y's input names the winning copy."""
    return manifest([task("X", delay_ms=delay), task("Y", "fixture_add", ["X"], {"value": binding("X")}, amount=4, delay_ms=child_delay)])


def find(events, kind, job, name, attempt=None):
    return [e for e in events if e["event_type"] == kind and e.get("job_id") == job and e.get("task_id") == name
            and (attempt is None or e.get("attempt_no") == attempt)]


def one(events, kind, job, name, attempt=None):
    found = find(events, kind, job, name, attempt)
    assert len(found) == 1, (kind, name, attempt, len(found))
    return found[0]


def worker_event(system, worker, kind, job, name, attempt, timeout=20):
    return wait_for(lambda: next((e for e in system.worker_events(worker) if e["event_type"] == kind and e.get("job_id") == job
                                  and e.get("task_id") == name and e.get("attempt_no") == attempt), None),
                    timeout=timeout, description=f"{kind} for {name} attempt {attempt} on {worker}")


def all_workers(system):
    return [e for w in system.workers for e in system.worker_events(w)]


def assert_child_reads_winner(system, done, winner):
    x, y = done["tasks"]["X"], done["tasks"]["Y"]
    accepted = x["outputs"]["value"]
    assert f"/attempts/{winner}/" in accepted["key"]
    child = next(a for a in y["attempts"] if a["state"] == "SUCCEEDED")
    assert child["inputs"]["value"] == accepted, "the child must be bound to the winner's exact object"
    assert system.api.get(accepted) == b"3"
    assert system.api.get(done["outputs"]["result"]) == b"7"


def assert_loser_stopped(system, worker, job, loser, winner):
    """The losing copy got STOP, interrupted its operation, sent no report, and confirmed the stop."""
    received = worker_event(system, worker, "worker_stop_received", job, "X", loser)
    stopped = worker_event(system, worker, "worker_operation_stopped", job, "X", loser)
    assert stopped["operation_terminated"] is True and stopped["child_processes_alive"] == 0
    assert not [e for e in system.worker_events(worker) if e["event_type"] == "worker_report_sent" and e.get("job_id") == job
                and e.get("task_id") == "X" and e.get("attempt_no") == loser], "a stopped copy must not report"
    confirmed = wait_for(lambda: next(iter(find(system.api.events(), "worker_stop_confirmed", job, "X", loser)), None),
                         timeout=10, description="stop confirmation")
    assert confirmed["winner_attempt_no"] == winner and confirmed["child_processes_alive"] == 0
    return received, stopped, confirmed


def test_a_backup_beats_a_slowed_worker_and_the_loser_is_stopped(ms5):
    system = ms5(SPECULATION_FALLBACK_MS=1500)
    slow = system.start_worker({"WORKER_SLOWDOWN": "5"})          # X takes 10 s here instead of 2 s
    m = chain(delay=2000)
    job = system.api.submit(m)
    worker_event(system, slow, "worker_operation_started", job, "X", 1)
    fast = system.start_worker()
    done = system.api.complete(job, timeout=40)
    x = done["tasks"]["X"]
    assert [a["role"] for a in x["attempts"]] == ["ORIGINAL", "BACKUP"]
    assert [a["state"] for a in x["attempts"]] == ["CANCELLED", "SUCCEEDED"]
    assert x["winner_attempt_no"] == 2
    assert x["attempts"][1]["identity"]["worker_session_id"] == system.worker_session(fast)
    assert x["speculation"]["basis"] == "FALLBACK" and x["speculation"]["threshold_ns"] == 1500 * 1_000_000
    assert_child_reads_winner(system, done, winner=2)
    received, stopped, confirmed = assert_loser_stopped(system, slow, job, loser=1, winner=2)
    events = system.api.events()
    original_start = one(events, "task_started", job, "X", 1)["elapsed_ns"]
    success = one(events, "task_succeeded", job, "X", 2)["elapsed_ns"]
    assert success - original_start < 10 * SECOND, "the backup won before the slowed original could finish"
    one(events, "attempt_stop_sent", job, "X", 1)
    check_history(m, system.api.status(job), events, all_workers(system))


def test_the_original_wins_when_its_backup_is_slower_and_the_backup_is_stopped(ms5):
    system = ms5(SPECULATION_FALLBACK_MS=1000)
    fast = system.start_worker()
    m = chain(delay=8000)                                          # 7 s for the second worker to come up
    job = system.api.submit(m)
    worker_event(system, fast, "worker_operation_started", job, "X", 1)
    slow = system.start_worker({"WORKER_SLOWDOWN": "5"})          # the backup would need 40 s
    worker_event(system, slow, "worker_operation_started", job, "X", 2)
    done = system.api.complete(job, timeout=40)
    x = done["tasks"]["X"]
    assert [a["state"] for a in x["attempts"]] == ["SUCCEEDED", "CANCELLED"]
    assert x["winner_attempt_no"] == 1
    assert x["attempts"][1]["role"] == "BACKUP" and x["attempts"][1]["backup_of_attempt_no"] == 1
    assert_child_reads_winner(system, done, winner=1)
    assert_loser_stopped(system, slow, job, loser=2, winner=1)
    check_history(m, system.api.status(job), system.api.events(), all_workers(system))


def test_a_backup_that_loses_its_lease_leaves_the_original_running_without_requeue(ms5):
    system = ms5(LEASE_TIMEOUT_MS=2000, SPECULATION_FALLBACK_MS=800)
    slow = system.start_worker({"WORKER_SLOWDOWN": "5"})          # X takes 10 s here
    m = chain(delay=2000)
    job = system.api.submit(m)
    worker_event(system, slow, "worker_operation_started", job, "X", 1)
    other = system.start_worker()
    worker_event(system, other, "worker_operation_started", job, "X", 2)
    # The backup goes silent, so only its lease may expire. Kubernetes has no SIGSTOP for a Pod, so on
    # Hokea the backup's Pod is force-deleted instead of paused; the scheduler sees the same silence.
    pausable = hasattr(system, "pause_worker")
    if pausable:
        system.pause_worker(other)
    else:
        system.kill_worker(other)
    try:
        done = system.api.complete(job, timeout=40)
    finally:
        if pausable:
            system.resume_worker(other)
    x = done["tasks"]["X"]
    assert [a["state"] for a in x["attempts"]] == ["SUCCEEDED", "EXPIRED"]
    events = system.api.events()
    expired = one(events, "lease_expired", job, "X", 2)
    assert expired["peer_attempt_no"] == 1 and expired["new_state"] == "RUNNING"
    assert len(find(events, "task_ready", job, "X")) == 1, "no requeue while the original survives"
    assert_child_reads_winner(system, done, winner=1)
    if pausable:
        wait_for(lambda: any(e["event_type"] in ("worker_lease_lost", "attempt_rejected") and e.get("job_id") == job and e.get("attempt_no") == 2
                             for e in system.worker_events(other)), timeout=15, description="the resumed backup learns its lease is gone")
    check_history(m, system.api.status(job), system.api.events(), all_workers(system))


def test_a_permanent_failure_fails_the_job_and_cancels_blocked_descendants(ms5):
    system = ms5()
    worker = system.start_worker({"ENABLE_TEST_HOOKS": "true", "TEST_FAIL_PERMANENT_TASK": "X"})
    m = chain(delay=100)
    job = system.api.submit(m)
    failed = wait_for(lambda: (s if (s := system.api.status(job))["state"] == "FAILED" else None), 20, "job failure")
    assert failed["failed_task_id"] == "X"
    assert failed["tasks"]["X"]["state"] == "FAILED" and failed["tasks"]["X"]["permanent_failure"] is True
    assert failed["tasks"]["Y"]["state"] == "CANCELLED"
    events = system.api.events()
    assert one(events, "job_failed", job, None)["reason"] == "PERMANENT_FAILURE"
    one(events, "task_cancelled", job, "Y")
    report = worker_event(system, worker, "worker_operation_failed", job, "X", 1)
    assert report["error"]["retryable"] is False
    check_history(m, failed, events, all_workers(system))


def test_a_retryable_failure_is_retried_and_counted(ms5):
    system = ms5()
    system.start_worker({"ENABLE_TEST_HOOKS": "true", "TEST_FAIL_FIRST_TASK": "X"})
    m = chain(delay=100)
    job = system.api.submit(m)
    done = system.api.complete(job, timeout=30)
    x = done["tasks"]["X"]
    assert [a["state"] for a in x["attempts"]] == ["FAILED", "SUCCEEDED"]
    assert x["failure_count"] == 1 and x["permanent_failure"] is False
    assert_child_reads_winner(system, done, winner=2)
    check_history(m, done, system.api.events(), all_workers(system))


def test_crash_recovery_without_a_backup_still_requeues_after_the_lease(ms5):
    system = ms5(LEASE_TIMEOUT_MS=2000, SPECULATION_FALLBACK_MS=30000)   # threshold far beyond the lease
    workers = [system.start_worker(), system.start_worker()]       # both polling before X exists
    m = chain(delay=10000)
    job = system.api.submit(m)
    holder = wait_for(lambda: system.api.status(job)["tasks"]["X"]["attempts"], 20, "X assignment")[0]
    a = next(w for w in workers if system.worker_session(w) == holder["identity"]["worker_session_id"])
    worker_event(system, a, "worker_operation_started", job, "X", 1)
    system.kill_worker(a)
    done = system.api.complete(job, timeout=40)
    x = done["tasks"]["X"]
    assert [a["state"] for a in x["attempts"]] == ["EXPIRED", "SUCCEEDED"]
    assert [a["role"] for a in x["attempts"]] == ["ORIGINAL", "ORIGINAL"]
    events = system.api.events()
    assert not find(events, "speculation_triggered", job, "X")
    expired = one(events, "lease_expired", job, "X", 1)
    reassigned = one(events, "task_assigned", job, "X", 2)
    assert reassigned["assigned_elapsed_ns"] - expired["last_alive_elapsed_ns"] <= 2 * SECOND + SLACK_NS
    assert_child_reads_winner(system, done, winner=2)
    check_history(m, done, events, all_workers(system))
