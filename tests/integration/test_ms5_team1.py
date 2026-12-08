"""Team 1's MS4 findings, rechecked over HTTP on the MS5 release (docs/ms5-red-team.md cites each test).

Every case names its (run, job, task) explicitly, so queue order can never be mistaken for a
protocol property: the disputed attempt-number finding (Team 1 4.1.2, 4.1.5, 4.5.2) is checked on
the same run, job and task on all four requeue paths, with a second job queued as a control. The
other cases cover duplicate start (4.2.3), the child-release delay (4.2.2), receipt replays and
expired reports (4.3.2-4.3.4), simultaneous readiness (4.5.4) and the worker operation timeout
versus silent lease expiry (4.5.3). No case depends on worker start-up timing.
"""
import json
import time

import pytest

from tests.harness.api import binding, check_history, manifest, request, task, wait_for

LEASE_MS = 3000


@pytest.fixture
def configured(request, monkeypatch):
    """Start the system with explicit scheduler settings (forwarded to Hokea by the adapter)."""
    def start(**settings):
        for key, value in settings.items():
            monkeypatch.setenv(key, str(value))
        system = request.getfixturevalue("system")
        status, health = request_health(system)
        assert status == 200, health
        return system, health
    return start


def request_health(system):
    return request(system.scheduler, "/v1/health")


def who(assignment):
    i = assignment["identity"]
    return i["job_id"], i["task_id"], i["attempt_no"]


def succeed(api, assignment, value="3", start=True):
    if start:
        assert api.start(assignment)[0] == 200
    output = api.put(value, assignment["output_prefix"] + "value")
    status, receipt = api.report(assignment, outputs={"value": output})
    assert status == 200, receipt
    return output, receipt


def record(system, name, value):
    (system.evidence / name).write_text(json.dumps(value, indent=2))


@pytest.mark.parametrize("path", ["failure-before-start", "failure-after-start", "expiry-before-start", "expiry-after-start"])
def test_the_same_task_always_gets_a_higher_attempt_number(configured, path):
    """4.1.2/4.1.5/4.5.2: on every requeue path the SAME (run, job, task) comes back as attempt 2 and the
    old holder is rejected. The control job queued meanwhile is what a probe that does not check the job
    id sees first: a different task's attempt 1."""
    system, _ = configured(LEASE_TIMEOUT_MS=LEASE_MS, SPECULATION_ENABLED="false")
    api = system.api
    m1 = manifest([task("X", delay_ms=100)])
    j1 = api.submit(m1)
    _, a1 = api.claim()
    assert who(a1) == (j1, "X", 1)
    if path.endswith("after-start"):
        assert api.start(a1)[0] == 200
    m2 = manifest([task("X", delay_ms=100)])
    j2 = api.submit(m2)                                          # control: a different job, queued now
    if path.startswith("failure"):
        assert api.report(a1, "FAILURE")[0] == 200
    else:
        wait_for(lambda: api.status(j1)["tasks"]["X"]["attempts"][0]["state"] == "EXPIRED", 10, "lease expiry")
    _, first = api.claim()
    assert who(first) == (j2, "X", 1), "FIFO: the control job was queued before the requeue"
    assert api.start(first)[0] == 200
    _, again = api.claim()
    assert who(again) == (j1, "X", 2), "the same job and task must come back with a higher attempt number"
    assert api.start(again)[0] == 200
    assert again["identity"]["scheduler_run_id"] == a1["identity"]["scheduler_run_id"]
    assert again["output_prefix"] != a1["output_prefix"]
    # The old holder can no longer change anything, whichever message it sends.
    stale_output = api.put("99", a1["output_prefix"] + "value")
    stale = api.report(a1, outputs={"value": stale_output})
    assert stale[0] == 409, stale
    succeed(api, again, start=False)
    succeed(api, first, start=False)
    done1, done2 = api.complete(j1, timeout=10), api.complete(j2, timeout=10)
    assert done1["tasks"]["X"]["outputs"]["value"]["key"].startswith(again["output_prefix"])
    assert [a["identity"]["attempt_no"] for a in done1["tasks"]["X"]["attempts"]] == [1, 2]
    events = api.events()
    record(system, "attempt-numbering.json", {"path": path, "first_holder": who(a1), "control_claim": who(first),
                                             "same_task_claim": who(again), "stale_report": stale})
    check_history(m1, done1, events)
    check_history(m2, done2, events)


def test_a_repeated_start_returns_the_same_receipt_and_the_attempt_can_still_succeed(configured):
    """4.2.3: start is idempotent per attempt. A retried start gets the saved receipt; success is then accepted."""
    system, _ = configured()
    api = system.api
    m = manifest([task("X")])
    job = api.submit(m)
    _, a = api.claim()
    first, second = api.start(a), api.start(a)
    assert first[0] == second[0] == 200 and first == second
    succeed(api, a, start=False)
    done = api.complete(job, timeout=10)
    events = api.events()
    assert len([e for e in events if e["event_type"] == "task_started"]) == 1
    record(system, "start-replay.json", {"first": first, "second": second})
    check_history(m, done, events)


def test_a_child_is_claimable_as_soon_as_its_parent_success_is_accepted(configured):
    """4.2.2: there is no dependency-propagation scan. The accepting command releases the child."""
    system, _ = configured()
    api = system.api
    m = manifest([task("P"), task("C", "fixture_add", ["P"], {"value": binding("P")}, amount=1)])
    job = api.submit(m)
    _, p = api.claim()
    assert who(p) == (job, "P", 1)
    assert api.start(p)[0] == 200
    output = api.put("3", p["output_prefix"] + "value")
    status, receipt = api.report(p, outputs={"value": output})
    returned = time.monotonic()
    assert status == 200
    code, c = api.claim()
    claimed = time.monotonic()
    assert code == 200 and who(c) == (job, "C", 1)
    snapshot = api.status(job)
    events = api.events()
    by_seq = {e["scheduler_event_seq"]: e for e in events}
    accepted = by_seq[receipt["scheduler_event_seq"]]
    released = next(e for e in events if e["event_type"] == "dependency_satisfied")
    ready = next(e for e in events if e["event_type"] == "task_ready" and e["task_id"] == "C")
    assert accepted["event_type"] == "task_succeeded" and accepted["task_id"] == "P"
    assert released["parent_success_event_seq"] == accepted["scheduler_event_seq"]
    # The same command: one request id, and nothing else happens between the acceptance and the release.
    assert accepted["request_id"] == released["request_id"] == ready["request_id"]
    assert [released["scheduler_event_seq"], ready["scheduler_event_seq"]] == [accepted["scheduler_event_seq"] + 1,
                                                                              accepted["scheduler_event_seq"] + 2]
    child_ready = snapshot["tasks"]["C"]["attempts"][0]["ready_elapsed_ns"]
    parent_report_received = snapshot["tasks"]["P"]["attempts"][0]["finished_elapsed_ns"]
    result = {"client_ms_from_parent_ack_to_child_claim": (claimed - returned) * 1000,
              "scheduler_ns_from_parent_acceptance_to_child_ready": child_ready - accepted["elapsed_ns"],
              # Not a release delay: the report command's own work before acceptance (verification, first-use JIT).
              "scheduler_ns_from_report_command_start_to_acceptance": accepted["elapsed_ns"] - parent_report_received,
              "parent_success_event_seq": accepted["scheduler_event_seq"],
              "dependency_satisfied_event_seq": released["scheduler_event_seq"],
              "child_ready_event_seq": ready["scheduler_event_seq"]}
    record(system, "child-release.json", result)
    assert 0 <= result["scheduler_ns_from_parent_acceptance_to_child_ready"] < 50_000_000
    assert result["client_ms_from_parent_ack_to_child_claim"] < 1000
    succeed(api, c, "4")
    check_history(m, api.complete(job, timeout=10), api.events())


def test_replays_return_saved_receipts_and_expired_reports_are_rejected_symmetrically(configured):
    """4.3.2-4.3.4: duplicate success and failure replays return the saved receipt (status, sequence,
    disposition) and change nothing; an expired attempt gets 409 LEASE_EXPIRED for SUCCESS and FAILURE."""
    system, _ = configured(LEASE_TIMEOUT_MS=LEASE_MS, SPECULATION_ENABLED="false")
    api = system.api
    out = {}
    # Success replay.
    ms = manifest([task("X")])
    js = api.submit(ms)
    _, a = api.claim()
    output, receipt = succeed(api, a)
    replay = api.report(a, outputs={"value": output})
    assert replay == (200, receipt)
    out["success"] = {"first": receipt, "replay": replay[1]}
    # Failure replay: one requeue, not two.
    mf = manifest([task("X")])
    jf = api.submit(mf)
    _, f = api.claim()
    assert who(f) == (jf, "X", 1) and api.start(f)[0] == 200
    first = api.report(f, "FAILURE")
    second = api.report(f, "FAILURE")
    assert first[0] == 200 and first == second
    out["failure"] = {"first": first[1], "replay": second[1]}
    # Expired attempt: both report types get the same 409.
    me = manifest([task("X")])
    je = api.submit(me)
    _, f2 = api.claim()
    assert who(f2) == (jf, "X", 2)
    succeed(api, f2)
    _, e = api.claim()
    assert who(e) == (je, "X", 1) and api.start(e)[0] == 200
    wait_for(lambda: api.status(je)["tasks"]["X"]["attempts"][0]["state"] == "EXPIRED", 10, "lease expiry")
    before = api.status(je)
    late = api.put("3", e["output_prefix"] + "value")
    expired_success = api.report(e, outputs={"value": late})
    expired_failure = api.report(e, "FAILURE")
    for status, body in (expired_success, expired_failure):
        assert status == 409 and body["error"]["code"] == "LEASE_EXPIRED", body
    after = api.status(je)
    assert {k: v for k, v in before.items() if k != "snapshot_event_seq"} == {k: v for k, v in after.items() if k != "snapshot_event_seq"}
    out["expired"] = {"success": expired_success, "failure": expired_failure}
    _, e2 = api.claim()
    assert who(e2) == (je, "X", 2)
    succeed(api, e2)
    events = api.events()
    count = lambda kind, job: len([x for x in events if x["event_type"] == kind and x.get("job_id") == job])
    assert count("task_succeeded", js) == 1 and count("completion_duplicate", js) == 1
    assert count("task_ready", jf) == 2, "the failure replay must not requeue a second time"
    assert count("task_failed", jf) == 1
    record(system, "replays-and-expired-reports.json", out)
    for m, j in ((ms, js), (mf, jf), (me, je)):
        check_history(m, api.complete(j, timeout=10), events)


def test_children_released_together_are_queued_in_task_id_order(configured):
    """4.5.4: children made ready by one acceptance enter the FIFO queue in ascending task-id order
    (the job keeps its tasks sorted by id), each with its own ready sequence number; claims follow it."""
    system, _ = configured()
    api = system.api
    kids = ["C2", "C1", "C3"]
    m = manifest([task("P")] + [task(k, "fixture_add", ["P"], {"value": binding("P")}, amount=1) for k in kids], final_task="C3")
    job = api.submit(m)
    _, p = api.claim()
    succeed(api, p)
    claims = [api.claim()[1] for _ in kids]
    assert [who(c)[1] for c in claims] == sorted(kids)
    snapshot = api.status(job)
    seqs = [snapshot["tasks"][k]["ready_seq"] for k in sorted(kids)]
    assert seqs == sorted(seqs)
    record(system, "simultaneous-readiness.json", {"manifest_order": kids, "task_id_order": sorted(kids), "claim_order": [who(c)[1] for c in claims], "ready_seq": seqs})
    for c in claims:
        succeed(api, c, "4")
    check_history(m, api.complete(job, timeout=10), api.events())


def test_a_worker_operation_timeout_is_a_reported_failure_not_a_lease_expiry(configured):
    """4.5.3: OPERATION_TIMEOUT_MS is enforced by the worker, which reports a retryable OPERATION_TIMEOUT
    failure while its lease is still valid. With MAX_TASK_FAILURES=2 the second timeout fails the job."""
    system, _ = configured(MAX_TASK_FAILURES=2, SPECULATION_ENABLED="false")
    worker = system.start_worker({"OPERATION_TIMEOUT_MS": "1000"})
    m = manifest([task("X", delay_ms=3000), task("Y", "fixture_add", ["X"], {"value": binding("X")}, amount=1)])
    job = system.api.submit(m)
    failed = wait_for(lambda: (s if (s := system.api.status(job))["state"] == "FAILED" else None), 30, "job failure after two timeouts")
    x = failed["tasks"]["X"]
    assert x["state"] == "FAILED" and x["failure_count"] == 2 and [a["state"] for a in x["attempts"]] == ["FAILED", "FAILED"]
    assert failed["tasks"]["Y"]["state"] == "CANCELLED"
    events = system.api.events()
    failures = [e for e in events if e["event_type"] == "task_failed" and e.get("task_id") == "X"]
    assert len(failures) == 2
    assert not [e for e in events if e["event_type"] == "lease_expired"], "a timed-out operation is reported, not left to expire"
    reports = [e for e in system.worker_events(worker) if e["event_type"] == "worker_operation_failed"]
    assert len(reports) == 2 and all(r["error"]["code"] == "OPERATION_TIMEOUT" and r["error"]["retryable"] for r in reports)
    record(system, "operation-timeout.json", {"scheduler_failures": failures, "worker_reports": reports})
    check_history(m, failed, events, system.worker_events(worker))
