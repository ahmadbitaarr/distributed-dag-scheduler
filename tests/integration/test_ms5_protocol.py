"""MS5 race cases driven directly over HTTP, with no worker processes.

The test plays both copies of task X itself, so it can force either winner, race two valid reports,
replay the winner's report and deliver the loser's messages late. Nothing depends on how quickly a
worker process or Pod starts, so these cases behave the same on every backend (native, Compose,
Hokea). The worker side of a stop (receipt, interruption, no report) is covered by
test_ms5_runtime.py with real workers.
"""
import concurrent.futures
import threading

import pytest

from tests.harness.api import check_history, uid, wait_for
from tests.integration.test_ms5_runtime import chain, ms5  # noqa: F401  (ms5 is a fixture)

# Threshold = max(SPECULATION_MIN_MS, SPECULATION_FALLBACK_MS) = 300 ms for a task with no history.
FAST = {"SPECULATION_FALLBACK_MS": 300}


def original_and_backup(api):
    """Claim and start X on session A, wait past the threshold, then claim the backup on session B."""
    _, original = api.claim()
    assert original["identity"]["task_id"] == "X" and original["identity"]["attempt_no"] == 1
    assert api.start(original)[0] == 200
    session = uid()

    def claim_backup():
        status, body = api.claim(session)          # a fresh claim id each time: empty claims are cached
        return body if status == 200 else None
    backup = wait_for(claim_backup, timeout=10, description="backup assignment")
    identity = backup["identity"]
    assert identity["task_id"] == "X" and identity["attempt_no"] == 2
    assert identity["worker_session_id"] != original["identity"]["worker_session_id"]
    assert backup["inputs"] == original["inputs"]
    assert backup["output_prefix"] != original["output_prefix"]
    assert api.start(backup)[0] == 200
    return original, backup


def upload(api, assignment, value):
    return api.put(value, assignment["output_prefix"] + "value")


def finish_child(api, job, expected_input, expected_bytes):
    """Y must be bound to the winner's exact object and read its bytes; completing it completes the job."""
    _, y = api.claim()
    assert y["identity"]["task_id"] == "Y"
    assert y["inputs"]["value"] == expected_input, "the child must read the winner's exact object"
    assert api.get(y["inputs"]["value"]) == expected_bytes
    assert api.start(y)[0] == 200
    result = upload(api, y, str(int(expected_bytes) + 4))
    assert api.report(y, outputs={"value": result})[0] == 200
    return api.complete(job, timeout=10)


@pytest.mark.parametrize("winner", ["original", "backup"])
def test_either_copy_wins_and_the_child_reads_its_bytes(ms5, winner):
    """Force each outcome with distinguishable outputs: one accepted success, one release, one job completion."""
    system = ms5(**FAST)
    api = system.api
    m = chain(delay=100)
    job = api.submit(m)
    original, backup = original_and_backup(api)
    copies = {"original": (original, "3"), "backup": (backup, "30")}       # different bytes per copy
    win, win_value = copies[winner]
    lose, lose_value = copies["backup" if winner == "original" else "original"]
    win_out, lose_out = upload(api, win, win_value), upload(api, lose, lose_value)

    status, receipt = api.report(win, outputs={"value": win_out})
    assert status == 200 and receipt["disposition"] == "ACCEPTED"
    # Exact replay of the winner's report: the saved receipt, not a second success.
    assert api.report(win, outputs={"value": win_out}) == (200, receipt)
    # The loser is told to stop on every contact, and its late messages cannot change anything.
    for _ in range(2):
        status, ack = api.heartbeat(lose)
        assert status == 200 and ack["disposition"] == "STOP"
    status, error = api.report(lose, outputs={"value": lose_out})
    assert status == 409 and error["error"]["code"] == "ATTEMPT_CANCELLED"
    assert api.start(lose)[0] == 409
    assert api.stopped(lose)[0] == 200

    snapshot = api.status(job)
    x = snapshot["tasks"]["X"]
    winner_no = win["identity"]["attempt_no"]
    assert x["state"] == "SUCCEEDED" and x["winner_attempt_no"] == winner_no
    assert x["outputs"]["value"] == win_out
    assert sorted(a["state"] for a in x["attempts"]) == ["CANCELLED", "SUCCEEDED"]
    assert [a["role"] for a in x["attempts"]] == ["ORIGINAL", "BACKUP"]

    done = finish_child(api, job, win_out, win_value.encode())
    assert api.get(done["outputs"]["result"]) == str(int(win_value) + 4).encode()
    events = api.events()
    of_x = lambda kind: [e for e in events if e["event_type"] == kind and e.get("task_id") == "X"]
    assert len(of_x("task_succeeded")) == 1
    assert len(of_x("completion_duplicate")) == 1
    assert len([e for e in events if e["event_type"] == "dependency_satisfied"]) == 1, "the child is released once"
    assert len([e for e in events if e["event_type"] == "job_completed"]) == 1
    # The first STOP is an event; every repeat is counted on the losing attempt.
    lose_no = lose["identity"]["attempt_no"]
    stops = of_x("attempt_stop_sent")
    assert len(stops) == 1 and stops[0]["attempt_no"] == lose_no
    assert done["tasks"]["X"]["attempts"][lose_no - 1]["stop_deliveries"] >= 2
    confirmed = of_x("worker_stop_confirmed")
    assert len(confirmed) == 1 and confirmed[0]["winner_attempt_no"] == winner_no
    check_history(m, done, events)


def test_two_valid_reports_race_and_exactly_one_is_accepted(ms5):
    """Both copies report a valid success at the same moment: exactly one is accepted, atomically."""
    system = ms5(**FAST)
    api = system.api
    m = chain(delay=100)
    job = api.submit(m)
    original, backup = original_and_backup(api)
    outputs = {1: upload(api, original, "3"), 2: upload(api, backup, "30")}
    gate = threading.Barrier(2)

    def report(assignment):
        gate.wait()
        return api.report(assignment, outputs={"value": outputs[assignment["identity"]["attempt_no"]]})
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        results = dict(zip((1, 2), pool.map(report, [original, backup])))
    accepted = [n for n, (status, _) in results.items() if status == 200]
    rejected = [n for n, (status, body) in results.items() if status == 409 and body["error"]["code"] == "ATTEMPT_CANCELLED"]
    assert len(accepted) == 1 and len(rejected) == 1, results
    winner = accepted[0]
    snapshot = api.status(job)
    assert snapshot["tasks"]["X"]["winner_attempt_no"] == winner
    assert snapshot["tasks"]["X"]["outputs"]["value"] == outputs[winner]
    done = finish_child(api, job, outputs[winner], b"3" if winner == 1 else b"30")
    events = api.events()
    assert len([e for e in events if e["event_type"] == "task_succeeded" and e.get("task_id") == "X"]) == 1
    check_history(m, done, events)


def test_a_delayed_backup_start_after_the_original_won_is_rejected(ms5):
    """The backup's start message arrives only after the original's success was accepted."""
    system = ms5(**FAST)
    api = system.api
    m = chain(delay=100)
    job = api.submit(m)
    _, original = api.claim()
    assert api.start(original)[0] == 200
    session = uid()
    backup = wait_for(lambda: (b if (c := api.claim(session))[0] == 200 and (b := c[1]) else None), 10, "backup assignment")
    assert backup["identity"]["attempt_no"] == 2
    out = upload(api, original, "3")
    assert api.report(original, outputs={"value": out})[0] == 200
    status, error = api.start(backup)                                    # the delayed start
    assert status == 409 and error["error"]["code"] == "ATTEMPT_CANCELLED"
    assert api.heartbeat(backup)[1]["disposition"] == "STOP"
    done = finish_child(api, job, out, b"3")
    x = done["tasks"]["X"]
    assert [a["state"] for a in x["attempts"]] == ["SUCCEEDED", "CANCELLED"]
    check_history(m, done, api.events())
