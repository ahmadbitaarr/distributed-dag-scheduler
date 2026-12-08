"""MS5 plot twist, measured: paired p99 of job completion time, ten healthy workers versus ten workers
of which one runs every operation 5x slower while heartbeating normally (WORKER_SLOWDOWN=5).

Runs only with MS5_P99=1 (the Hokea benchmark package sets it). It lives outside pytest.ini testpaths,
so `make test` does not collect it. Scoring and the
workload generator are in benchmarks/ms5_p99.py. Each fleet gets a fresh store, scheduler and ten
workers, the same seeded jobs and arrival times, and the same speculation settings. Trials alternate
the fleet order. A separate calibration with speculation off checks that the slowed worker really
takes 5x as long and keeps renewing its lease.
"""
import json
import os
import statistics
import time
from pathlib import Path

import pytest

from benchmarks.ms5_p99 import compact, nearest_rank, score, table, workload
from tests.harness.api import binding, manifest, request, task, wait_for

pytestmark = pytest.mark.skipif(os.environ.get("MS5_P99") != "1", reason="set MS5_P99=1 to run the paired p99 benchmark")

TRIALS = int(os.environ.get("MS5_P99_TRIALS", "3"))
JOBS = int(os.environ.get("MS5_P99_JOBS", "100"))           # measured jobs per fleet per trial
WARMUP = int(os.environ.get("MS5_P99_WARMUP", "10"))        # submitted first, completed, not scored
RATE = float(os.environ.get("MS5_P99_RATE", "1.0"))         # open-loop arrivals per second
SEED = int(os.environ.get("MS5_P99_SEED", "4094"))
DRAIN_S = float(os.environ.get("MS5_P99_DRAIN_S", "180"))   # after the last arrival
WORKERS, SLOWDOWN = 10, "5"
SETTINGS = {"SPECULATION_ENABLED": "true",
            "SPECULATION_MULTIPLIER": os.environ.get("MS5_P99_MULTIPLIER", "1.5"),
            "SPECULATION_MIN_MS": "200", "SPECULATION_FALLBACK_MS": "2000",
            "SPECULATION_MIN_SAMPLES": "3", "SPECULATION_MAX_BACKUPS": "2",
            "SPECULATION_SLOW_GRACE_MS": os.environ.get("MS5_P99_SLOW_GRACE_MS", "300")}
ORDER = [(trial, fleet) for trial in range(1, TRIALS + 1)
         for fleet in (("healthy", "slow") if trial % 2 else ("slow", "healthy"))]


def run_root(config):
    return Path(os.environ.get("MS2_EVIDENCE_DIR", "results/latest-tests")) / config._ms2_run_label


@pytest.fixture
def configured(request, monkeypatch):
    def start(settings):
        for key, value in settings.items():
            monkeypatch.setenv(key, value)
        system = request.getfixturevalue("system")
        status, health = request_health(system)
        assert status == 200, health
        return system, health
    return start


def request_health(system):
    return request(system.scheduler, "/v1/health")


def submit(api, value):
    """Submit with retry on 503 OVERLOADED (MS3 load shedding); the receipt makes a retry harmless."""
    for _ in range(200):
        status, body = request(api.scheduler, "/v1/jobs", {"scheduler_run_id": api.run_id, "manifest": value})
        if status in (200, 201):
            api.job_ids.append(value["job_id"])
            api.manifests[value["job_id"]] = value
            return value["job_id"]
        assert status == 503, (status, body)
        time.sleep(0.02)
    raise AssertionError("submission kept failing with 503")


def terminal_jobs(api, cursor, seen):
    """Read new events; record job_completed / job_failed per job (a second one is a duplicate)."""
    while True:
        status, page = request(api.scheduler, f"/v1/events?after={cursor[0]}&limit=1000")
        assert status == 200 and page["scheduler_run_id"] == api.run_id
        for e in page["events"]:
            if e["event_type"] in ("job_completed", "job_failed"):
                seen.setdefault(e["job_id"], []).append(e["event_type"])
        cursor[0] = page["next_after"]
        if not page["has_more"]:
            return


def session_stats(snapshots, sessions):
    """Per worker session: attempts assigned, started, outcome, lease renewals and run time / task delay."""
    names = {v: k for k, v in sessions.items()}
    stats = {}
    for snap in snapshots.values():
        for name, t in snap["tasks"].items():
            for a in t["attempts"]:
                sid = a["identity"]["worker_session_id"]
                s = stats.setdefault(names.get(sid, sid), {"attempts": 0, "backups": 0, "started": 0, "succeeded": 0,
                                                           "cancelled": 0, "expired": 0, "failed": 0, "renewals": 0, "run_ratios": []})
                s["attempts"] += 1
                s["backups"] += a["role"] == "BACKUP"
                s["started"] += a["started_elapsed_ns"] is not None
                s["renewals"] += a["lease_renewals"]
                key = {"SUCCEEDED": "succeeded", "CANCELLED": "cancelled", "EXPIRED": "expired", "FAILED": "failed"}.get(a["state"])
                if key:
                    s[key] += 1
    return stats


def run_ratios(snapshots, manifests, sessions):
    """Run time (start to accepted report) divided by the task's nominal delay, per session, for successes."""
    names = {v: k for k, v in sessions.items()}
    ratios = {}
    for job, snap in snapshots.items():
        delays = {t["task_id"]: t["parameters"].get("delay_ms") for t in manifests[job]["tasks"]}
        for name, t in snap["tasks"].items():
            for a in t["attempts"]:
                if a["state"] == "SUCCEEDED" and a["started_elapsed_ns"] and a["finished_elapsed_ns"] and delays.get(name):
                    sid = names.get(a["identity"]["worker_session_id"], a["identity"]["worker_session_id"])
                    ratios.setdefault(sid, []).append((a["finished_elapsed_ns"] - a["started_elapsed_ns"]) / (delays[name] * 1e6))
    return {k: {"count": len(v), "median": statistics.median(v)} for k, v in ratios.items()}


def test_calibration_slowed_worker_runs_5x_and_keeps_renewing(configured):
    """Speculation off, so nothing is cancelled: the slowed worker's own run times and renewals are visible."""
    system, health = configured({"SPECULATION_ENABLED": "false"})
    api = system.api
    slow = system.start_worker({"WORKER_SLOWDOWN": SLOWDOWN})
    jobs = [submit(api, manifest([task("X", value=1, delay_ms=600)])) for _ in range(3)]
    for job in jobs:
        api.complete(job, timeout=60)
    normal = system.start_worker()
    jobs += [submit(api, manifest([task("X", value=1, delay_ms=600)])) for _ in range(6)]
    for job in jobs[3:]:
        api.complete(job, timeout=60)
    sessions = {w: system.worker_session(w) for w in (slow, normal)}
    snapshots = {job: api.status(job) for job in jobs}
    ratios = run_ratios(snapshots, api.manifests, sessions)
    stats = session_stats(snapshots, sessions)
    result = {"settings": health.get("settings"), "sessions": sessions, "run_time_over_delay": ratios, "per_session": stats}
    (system.evidence / "p99-calibration.json").write_text(json.dumps(result, indent=2))
    assert ratios[slow]["count"] >= 3 and ratios[normal]["count"] >= 1, ratios
    measured = ratios[slow]["median"] / ratios[normal]["median"]
    result["slow_over_normal"] = measured
    (system.evidence / "p99-calibration.json").write_text(json.dumps(result, indent=2))
    print("P99-CALIBRATION " + json.dumps({"slow_over_normal": measured, "run_time_over_delay": ratios,
                                           "slowed": stats[slow]}))
    assert 4.0 <= measured <= 6.0, measured
    assert stats[slow]["renewals"] >= 2 * stats[slow]["succeeded"], "the slowed worker must keep heartbeating"
    assert stats[slow]["expired"] == 0


@pytest.mark.parametrize("trial,fleet", ORDER, ids=[f"trial{t}-{f}" for t, f in ORDER])
def test_fleet(configured, trial, fleet):
    system, health = configured(SETTINGS)
    api = system.api
    # The slowed worker starts first so that it is polling from the beginning and does get work.
    names = [system.start_worker({"WORKER_SLOWDOWN": SLOWDOWN} if fleet == "slow" and i == 0 else None) for i in range(WORKERS)]
    sessions = {w: system.worker_session(w) for w in names}
    jobs = workload(SEED, trial, WARMUP + JOBS, RATE, task, binding, manifest)
    for i, job in enumerate(jobs):
        job["warmup"] = i < WARMUP
    cursor, seen = [0], {}
    began = time.monotonic()
    for job in jobs:
        delay = began + job["offset_s"] - time.monotonic()
        if delay > 0:
            time.sleep(delay)
        job["submitted_offset_s"] = round(time.monotonic() - began, 3)
        submit(api, job["manifest"])
        terminal_jobs(api, cursor, seen)
    ids = [j["manifest"]["job_id"] for j in jobs]
    try:
        wait_for(lambda: (terminal_jobs(api, cursor, seen), all(i in seen for i in ids))[1], timeout=DRAIN_S,
                 description="every planned job to finish")
    except AssertionError:
        pass                                                             # recorded below as missing jobs
    terminal_jobs(api, cursor, seen)
    snapshots = {i: api.status(i) for i in ids}
    problems = []
    rows = []
    for job in jobs:
        jid = job["manifest"]["job_id"]
        snap = snapshots[jid]
        row = {"job_id": jid, "kind": job["kind"], "warmup": job["warmup"], "structure_sha256": job["structure_sha256"],
               "offset_s": job["offset_s"], "submitted_offset_s": job["submitted_offset_s"], "state": snap["state"],
               "accepted_elapsed_ns": snap["accepted_elapsed_ns"], "completed_elapsed_ns": snap["completed_elapsed_ns"],
               "duration_ns": snap["duration_ns"], "terminal_events": seen.get(jid, [])}
        if snap["state"] == "SUCCEEDED":
            row["result_ok"] = api.get(snap["outputs"]["result"]) == job["expected_result"].encode()
            row["backups"] = sum(a["role"] == "BACKUP" for t in snap["tasks"].values() for a in t["attempts"])
            row["backup_wins"] = sum(t["attempts"][t["winner_attempt_no"] - 1]["role"] == "BACKUP" for t in snap["tasks"].values())
        if not job["warmup"]:
            if snap["state"] != "SUCCEEDED":
                problems.append(f"job {jid} ended {snap['state']}")
            elif not row["result_ok"]:
                problems.append(f"job {jid} has a wrong result")
            if len(row["terminal_events"]) != 1:
                problems.append(f"job {jid} has terminal events {row['terminal_events']}")
        rows.append(row)
    measured = [r["duration_ns"] for r in rows if not r["warmup"] and r["duration_ns"] is not None]
    stats = session_stats(snapshots, sessions)
    status, metrics = request(system.scheduler, "/v1/metrics")
    result = {"trial": trial, "fleet": fleet, "order_index": ORDER.index((trial, fleet)),
              "settings": SETTINGS, "deployed_settings": health.get("settings"), "seed": SEED, "rate_per_s": RATE,
              "warmup_jobs": WARMUP, "measured_jobs": JOBS, "workers": WORKERS,
              "slowed_worker": names[0] if fleet == "slow" else None, "sessions": sessions,
              "per_session": stats, "run_time_over_delay": run_ratios(snapshots, api.manifests, sessions),
              "metrics": metrics if status == 200 else None,
              "p99_ns": nearest_rank(measured), "p50_ns": nearest_rank(measured, 0.5),
              "wall_s": round(time.monotonic() - began, 3), "jobs": rows, "problems": problems}
    (system.evidence / "p99-fleet.json").write_text(json.dumps(result, indent=2))
    # Also in pytest's output (the runner shows it with -rA), so the numbers survive a failed copy-out.
    counters = (metrics or {}).get("counters", {}) if status == 200 else {}
    print("P99-FLEET " + json.dumps({
        "trial": trial, "fleet": fleet, "n": len(measured), "p99_ns": result["p99_ns"], "p50_ns": result["p50_ns"],
        "wall_s": result["wall_s"], "problems": problems, "slowed": stats.get(names[0]) if fleet == "slow" else None,
        "counters": {k: counters.get(k) for k in ("speculations_triggered", "backups_assigned", "backup_wins",
                                                  "original_wins", "attempts_cancelled", "expired_attempts")},
        "measured_duration_ns": measured}))
    if fleet == "slow":
        slowed = stats.get(names[0], {})
        assert slowed.get("attempts", 0) > 0, "the slowed worker never received work: an idle slow worker proves nothing"
        assert slowed.get("renewals", 0) > 0, "the slowed worker must keep renewing"
    assert not problems, problems


def test_score_the_paired_comparison(request):
    root = run_root(request.config)
    fleets = [json.loads(p.read_text()) for p in sorted(root.glob("*/p99-fleet.json"))]
    result = score(fleets)
    (root / "p99-score.json").write_text(json.dumps(result, indent=2))
    (root / "p99-score.md").write_text(table(result))
    print(table(result))
    print("P99-SCORE " + json.dumps({k: result[k] for k in ("pairs", "pooled", "valid", "passed", "problems")}))
    compact(root)                    # last test of the run: shrink the evidence before Hokea copies it out
    assert result["valid"], result["problems"]
    assert result["passed"], table(result)
