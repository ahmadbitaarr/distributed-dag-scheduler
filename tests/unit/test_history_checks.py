"""Step 8: the history checker falsifies each safety invariant on a real saved history.

The sample in results/handoffs/step-08/sample-history was exported by the harness from a
real three-job run of the committed functional workload. Each test injects one violation.
"""
import copy
import json
import shutil
import pytest
from tests.harness.api import HistoryViolation, check_history
from tests.harness.check_evidence import check_directory, load_worker_events, main
from tests.harness.runtime import ROOT

SAMPLE = ROOT / "results/handoffs/step-08/sample-history"


@pytest.fixture
def history():
    events = [json.loads(line) for line in (SAMPLE / "events.jsonl").read_text().splitlines()]
    manifests = json.loads((SAMPLE / "manifests.json").read_text())
    snapshots = json.loads((SAMPLE / "snapshots.json").read_text())
    job = next(iter(manifests))
    return {"events": events, "manifest": manifests[job], "snapshot": snapshots[job], "job": job,
            "workers": load_worker_events(SAMPLE)}


def check(h):
    check_history(h["manifest"], h["snapshot"], h["events"], h["workers"])


def resequence(events):
    for i, e in enumerate(events, 1):
        e["scheduler_event_seq"] = i
    return events


def find(h, kind, task):
    return next(i for i, e in enumerate(h["events"]) if e["event_type"] == kind and e.get("job_id") == h["job"] and e.get("task_id") == task)


def violated(h, fragment):
    with pytest.raises(HistoryViolation, match=fragment):
        check(h)


def test_sample_history_is_valid(history):
    check(history)
    assert len(check_directory(SAMPLE)) == 3


def test_missing_start_event_is_detected(history):
    # Drop task_started for D; also drop the worker event joined to it so only the scheduler gap remains.
    i = find(history, "task_started", "D")
    del history["events"][i]
    resequence(history["events"])
    history["workers"] = [w for w in history["workers"] if not (w.get("job_id") == history["job"] and w.get("task_id") == "D")]
    violated(history, "succeeded without an accepted start")


def test_sequence_gap_is_detected(history):
    del history["events"][5]
    violated(history, "gap")


def test_duplicate_logical_completion_is_detected(history):
    i = find(history, "task_succeeded", "B")
    history["events"].insert(i + 1, copy.deepcopy(history["events"][i]))   # a second accepted success for B
    resequence(history["events"])
    violated(history, "duplicate logical completion of B")


def test_child_assigned_before_parent_success_is_detected(history):
    child = history["events"].pop(find(history, "task_assigned", "D"))
    history["events"].insert(find(history, "task_succeeded", "C"), child)
    resequence(history["events"])
    violated(history, "D assigned before parents")


def test_success_from_non_owner_is_detected(history):
    i = find(history, "task_succeeded", "A")
    history["events"][i]["worker_session_id"] = "00000000-0000-4000-8000-00000000dead"
    violated(history, "success from a non-owner")


def test_success_from_expired_attempt_is_detected(history):
    # MS3: insert a lease expiry for B's only attempt just before its success.
    i = find(history, "task_succeeded", "B")
    success = history["events"][i]
    expiry = {**success, "event_type": "lease_expired", "old_state": "RUNNING", "new_state": "READY"}
    for key in ("report", "outputs"):
        expiry.pop(key, None)
    history["events"].insert(i, expiry)
    resequence(history["events"])
    violated(history, "success from expired attempt 1")


def test_expiry_of_a_non_owner_is_detected(history):
    i = find(history, "task_assigned", "C")
    stray = {**history["events"][i], "event_type": "lease_expired", "worker_session_id": "00000000-0000-4000-8000-00000000beef"}
    history["events"].insert(i + 1, stray)
    resequence(history["events"])
    violated(history, "lease expiry for a non-owner")


def test_success_without_success_report_is_detected(history):
    i = find(history, "task_succeeded", "E")
    history["events"][i]["report"] = {**history["events"][i]["report"], "outcome": "FAILURE"}
    violated(history, "without a matching SUCCESS report")


def test_early_job_completion_is_detected(history):
    done = history["events"].pop(next(i for i, e in enumerate(history["events"]) if e["event_type"] == "job_completed" and e["job_id"] == history["job"]))
    history["events"].insert(find(history, "task_succeeded", "E"), done)
    resequence(history["events"])
    violated(history, "job completed before")


def test_two_active_owners_are_detected(history):
    i = find(history, "task_assigned", "C")
    twin = copy.deepcopy(history["events"][i])
    twin["worker_session_id"] = "00000000-0000-4000-8000-00000000beef"
    history["events"].insert(i + 1, twin)
    resequence(history["events"])
    violated(history, "two active owners")


def test_worker_operation_without_matching_ack_is_detected(history):
    op = next(w for w in history["workers"] if w["event_type"] == "worker_operation_started" and w["job_id"] == history["job"] and w["task_id"] == "B")
    op["ack_scheduler_event_seq"] = history["events"][find(history, "task_started", "C")]["scheduler_event_seq"]
    violated(history, "joined to the wrong scheduler start")


def test_snapshot_disagreeing_with_history_is_detected(history):
    history["snapshot"] = {**history["snapshot"], "state": "RUNNING"}
    violated(history, "snapshot job state disagrees")


def test_offline_checker_detects_truncated_export(tmp_path):
    target = tmp_path / "evidence"
    shutil.copytree(SAMPLE, target)
    lines = (target / "events.jsonl").read_text().splitlines()
    (target / "events.jsonl").write_text("\n".join(lines[:-3]) + "\n")
    assert main([str(SAMPLE)]) == 0
    assert main([str(target)]) == 1


def older_snapshot(history, before_task):
    """The job's snapshot as it was just before `before_task` succeeded (a still-running job)."""
    cut = history["events"][find(history, "task_succeeded", before_task)]["scheduler_event_seq"] - 1
    later = {e["task_id"] for e in history["events"] if e.get("job_id") == history["job"]
             and e["event_type"] == "task_succeeded" and e["scheduler_event_seq"] > cut}
    snapshot = copy.deepcopy(history["snapshot"])
    snapshot.update({"state": "RUNNING", "snapshot_event_seq": cut})
    for name in later:
        snapshot["tasks"][name]["state"] = "RUNNING"
    return snapshot


def test_snapshot_older_than_history_is_consistent(history):
    # Step 12 regression: a censored benchmark run snapshotted a running job, then read history that
    # already contained a later success. That is consistent and must not be reported as a violation.
    history["snapshot"] = older_snapshot(history, "E")
    check(history)


def test_older_snapshot_still_detects_a_missing_covered_success(history):
    snapshot = older_snapshot(history, "E")
    snapshot["tasks"]["D"]["state"] = "RUNNING"          # D's success is inside the covered prefix
    history["snapshot"] = snapshot
    violated(history, "snapshot successes disagree")


# ---- MS5: an original and a backup race; one accepted success, the loser stopped ----
# The samples in ms5_sample_history/ are real exports from tests/integration/test_ms5_runtime.py
# (worker idle-poll lines dropped). backup_wins: X's original ran on a 5x slowed worker, a backup
# on a normal worker won, the original was cancelled, told to stop, and confirmed. original_wins:
# the reverse. permanent_failure: X failed permanently, the job failed and Y was cancelled.

MS5 = ROOT / "tests/unit/ms5_sample_history"


def load(name):
    directory = MS5 / name
    events = [json.loads(line) for line in (directory / "events.jsonl").read_text().splitlines()]
    manifests = json.loads((directory / "manifests.json").read_text())
    snapshots = json.loads((directory / "snapshots.json").read_text())
    job = next(iter(manifests))
    return {"events": events, "manifest": manifests[job], "snapshot": snapshots[job], "job": job,
            "workers": load_worker_events(directory)}


@pytest.fixture
def race():
    return load("backup_wins")


def at(h, kind, task, attempt):
    return next(i for i, e in enumerate(h["events"]) if e["event_type"] == kind and e.get("task_id") == task and e.get("attempt_no") == attempt)


@pytest.mark.parametrize("name", ["backup_wins", "original_wins", "permanent_failure"])
def test_ms5_histories_are_valid(name):
    check(load(name))
    assert len(check_directory(MS5 / name)) == 1


def test_ms5_samples_show_one_winner_and_a_stopped_loser():
    h = load("backup_wins")
    kinds = [(e["event_type"], e.get("task_id"), e.get("attempt_no")) for e in h["events"]]
    assert ("speculation_triggered", "X", 1) in kinds and ("attempt_cancelled", "X", 1) in kinds
    assert ("attempt_stop_sent", "X", 1) in kinds and ("worker_stop_confirmed", "X", 1) in kinds
    assert [e for e in h["events"] if e["event_type"] == "task_succeeded" and e["task_id"] == "X"][0]["attempt_no"] == 2
    stopped = [w for w in h["workers"] if w["event_type"] == "worker_operation_stopped"]
    assert len(stopped) == 1 and stopped[0]["interrupted"] is True and stopped[0]["child_processes_alive"] == 0


def test_third_owner_is_detected(race):
    i = at(race, "task_assigned", "X", 2)
    third = copy.deepcopy(race["events"][i])
    third.update({"attempt_no": 3, "worker_session_id": "00000000-0000-4000-8000-00000000beef"})
    race["events"].insert(i + 1, third)
    resequence(race["events"])
    violated(race, "three active owners for X")


def test_unmarked_second_owner_is_detected(race):
    race["events"][at(race, "task_assigned", "X", 2)]["role"] = "ORIGINAL"
    violated(race, "two active owners for X")


def test_backup_on_the_same_worker_is_detected(race):
    original = race["events"][at(race, "task_assigned", "X", 1)]["worker_session_id"]
    race["events"][at(race, "task_assigned", "X", 2)]["worker_session_id"] = original
    violated(race, "same worker as its original")


def test_backup_naming_a_dead_original_is_detected(race):
    race["events"][at(race, "task_assigned", "X", 2)]["backup_of_attempt_no"] = 7
    violated(race, "not its live copy")


def test_two_winners_are_detected(race):
    i = at(race, "task_succeeded", "X", 2)
    loser = race["events"][at(race, "task_assigned", "X", 1)]
    second = copy.deepcopy(race["events"][i])
    second.update({"attempt_no": 1, "worker_session_id": loser["worker_session_id"]})
    race["events"].insert(i + 1, second)
    resequence(race["events"])
    violated(race, "duplicate logical completion of X")


def test_child_reading_the_losers_bytes_is_detected(race):
    i = at(race, "task_assigned", "Y", 1)
    losing = dict(race["events"][i]["inputs"]["value"])
    losing["key"] = losing["key"].replace("/attempts/2/", "/attempts/1/")
    race["events"][i]["inputs"]["value"] = losing
    violated(race, "instead of X's accepted output")


def test_child_bytes_are_also_checked_in_the_snapshot(race):
    attempt = next(a for a in race["snapshot"]["tasks"]["Y"]["attempts"] if a["state"] == "SUCCEEDED")
    attempt["inputs"]["value"] = {**attempt["inputs"]["value"], "sha256": "0" * 64}
    for e in race["events"]:
        e.pop("inputs", None)                           # only the snapshot carries the evidence now
    violated(race, "instead of X's accepted output")


def test_cancellation_before_any_success_is_detected(race):
    i, j = at(race, "task_succeeded", "X", 2), at(race, "attempt_cancelled", "X", 1)
    race["events"].insert(i, race["events"].pop(j))
    resequence(race["events"])
    violated(race, "cancelled before any success was accepted")


def test_winner_leaving_a_copy_live_is_detected(race):
    race["events"][at(race, "task_succeeded", "X", 2)]["cancelled_attempt_nos"] = []
    violated(race, "left copies")


def test_late_success_from_the_cancelled_loser_is_detected(race):
    i = at(race, "attempt_cancelled", "X", 1)
    late = copy.deepcopy(race["events"][at(race, "task_succeeded", "X", 2)])
    late.update({"attempt_no": 1, "worker_session_id": race["events"][i]["worker_session_id"]})
    race["events"].insert(i + 1, late)
    resequence(race["events"])
    violated(race, "duplicate logical completion of X")


def test_completion_after_a_job_failure_is_detected():
    h = load("permanent_failure")
    h["events"].append({**h["events"][-1], "event_type": "job_completed", "task_id": None})
    resequence(h["events"])
    violated(h, "job completed")
