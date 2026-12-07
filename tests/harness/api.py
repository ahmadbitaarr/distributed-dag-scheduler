"""Standard-library client: assertions remain outside deployment adapters."""
import hashlib
import json
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path


def uid():
    return str(uuid.uuid4())


def request(base, path, body=None, method=None, headers=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(base + path, data=data, method=method or ("POST" if body is not None else "GET"),
                                 headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=6) as response:
            raw = response.read()
            return response.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as error:
        raw = error.read()
        return error.code, json.loads(raw) if raw else None


def wait_for(predicate, timeout=20, description="condition"):
    deadline = time.monotonic() + timeout
    while True:
        result = predicate()
        if result:
            return result
        if time.monotonic() >= deadline:
            raise AssertionError(f"Timed out waiting for {description}")
        time.sleep(0.025)


def task(name, operation="fixture_write", parents=(), inputs=None, **parameters):
    outputs = {"fixture_format": "text", "video_inspect": "metadata", "video_transcode": "video",
               "video_thumbnail": "image", "fixture_subtitles": "subtitles", "video_publish": "manifest"}
    if operation == "fixture_write" and "value" not in parameters:
        parameters["value"] = 3
    return {"task_id": name, "operation": operation, "parameters": parameters,
            "parents": list(parents), "inputs": inputs or {}, "outputs": [outputs.get(operation, "value")]}


def binding(parent, output="value"):
    return {"task_id": parent, "output_name": output}


def manifest(tasks, final_task=None, output="value"):
    return {"schema_version": 1, "job_id": uid(), "tasks": tasks,
            "final_outputs": {"result": binding(final_task or tasks[-1]["task_id"], output)}}


def functional(delay=100):
    return manifest([
        task("A", value=3, delay_ms=delay),
        task("B", "fixture_add", ["A"], {"value": binding("A")}, amount=4, delay_ms=delay),
        task("C", "fixture_multiply", ["A"], {"value": binding("A")}, amount=5, delay_ms=delay),
        task("D", "fixture_sum", ["B", "C"], {"left": binding("B"), "right": binding("C")}, delay_ms=delay),
        task("E", "fixture_format", ["D"], {"value": binding("D")}, delay_ms=delay),
    ], output="text")


def benchmark_manifest():
    ts = [task("A", value=1, delay_ms=100)]
    for name, amount in zip("BCD", [1, 2, 3]):
        ts.append(task(name, "fixture_add", ["A"], {"value": binding("A")}, amount=amount, delay_ms=100))
    ts += [task("E", "fixture_sum", list("BCD"), {n: binding(n) for n in "BCD"}, delay_ms=100),
           task("F", "fixture_format", ["E"], {"value": binding("E")}, delay_ms=100)]
    return manifest(ts, output="text")


def video_manifest(video, subtitles):
    source = {"video": {"source": video}}
    return manifest([
        task("inspect", "video_inspect", inputs=source),
        task("transcode720", "video_transcode", ["inspect"], source, height=720),
        task("transcode360", "video_transcode", ["inspect"], source, height=360),
        task("thumbnail", "video_thumbnail", ["inspect"], source),
        task("subtitles", "fixture_subtitles", ["inspect"], {"srt": {"source": subtitles}}),
        task("publish", "video_publish", ["transcode720", "transcode360", "thumbnail", "subtitles"], {
            "video720": binding("transcode720", "video"), "video360": binding("transcode360", "video"),
            "image": binding("thumbnail", "image"), "subtitles": binding("subtitles", "subtitles")}),
    ], output="manifest")


class Api:
    def __init__(self, scheduler, artifacts):
        self.scheduler, self.artifacts = scheduler, artifacts
        status, data = request(scheduler, "/v1/health")
        assert status == 200, data
        self.run_id = data["scheduler_run_id"]
        self.job_ids = []
        self.manifests = {}

    def submit(self, value):
        status, data = request(self.scheduler, "/v1/jobs", {"scheduler_run_id": self.run_id, "manifest": value})
        assert status in (200, 201), (status, data)
        if value["job_id"] not in self.job_ids:
            self.job_ids.append(value["job_id"])
        self.manifests[value["job_id"]] = value
        return value["job_id"]

    def status(self, job):
        status, data = request(self.scheduler, f"/v1/jobs/{job}")
        assert status == 200, data
        assert data["scheduler_run_id"] == self.run_id
        return data

    def complete(self, job, timeout=30):
        return wait_for(lambda: (s if (s := self.status(job))["state"] == "SUCCEEDED" else None), timeout, f"job {job} success")

    def events(self):
        events, cursor = [], 0
        while True:
            status, page = request(self.scheduler, f"/v1/events?after={cursor}&limit=1000")
            assert status == 200 and page["scheduler_run_id"] == self.run_id
            events.extend(page["events"])
            cursor = page["next_after"]
            if not page["has_more"]:
                break
        assert [e["scheduler_event_seq"] for e in events] == list(range(1, cursor + 1)), "Event loss"
        return events

    def claim(self, session=None, claim_id=None):
        body = {"scheduler_run_id": self.run_id, "worker_session_id": session or uid(), "claim_id": claim_id or uid()}
        return request(self.scheduler, "/v1/work/claim", body)

    def start(self, assignment):
        return request(self.scheduler, "/v1/attempts/start", assignment["identity"])

    def put(self, content, key=None, media="application/json"):
        content = content.encode() if isinstance(content, str) else content
        key = key or f"inputs/{uid()}/input"
        descriptor = {"key": key, "length": len(content), "sha256": hashlib.sha256(content).hexdigest(), "media_type": media}
        req = urllib.request.Request(self.artifacts + "/v1/objects/" + key, content, method="PUT",
                                     headers={"X-Content-SHA256": descriptor["sha256"], "Content-Type": media})
        with urllib.request.urlopen(req, timeout=6) as response:
            assert response.status in (200, 201)
            return json.load(response)

    def get(self, descriptor):
        with urllib.request.urlopen(self.artifacts + "/v1/objects/" + descriptor["key"], timeout=6) as response:
            content = response.read()
        assert len(content) == descriptor["length"]
        assert hashlib.sha256(content).hexdigest() == descriptor["sha256"]
        return content

    def report(self, assignment, outcome="SUCCESS", outputs=None, retryable=None):
        """retryable=False reports a permanent failure (MS5); None keeps the MS3 wire shape."""
        error = {"code": "TEST_FAILURE", "message": "Controlled failure"} if outcome == "FAILURE" else None
        if error is not None and retryable is not None:
            error["retryable"] = retryable
        body = {"identity": assignment["identity"], "outcome": outcome, "outputs": outputs or {}, "error": error}
        return request(self.scheduler, "/v1/attempts/report", body)

    def heartbeat(self, assignment):
        """200 RENEWED, 200 STOP (a cancelled copy must stop), or 409 when the lease is gone."""
        return request(self.scheduler, "/v1/attempts/heartbeat", assignment["identity"])

    def stopped(self, assignment, interrupted=True, children=0, latency_ns=0):
        body = {"identity": assignment["identity"], "interrupted": interrupted, "child_processes_alive": children, "stop_latency_ns": latency_ns}
        return request(self.scheduler, "/v1/attempts/stopped", body)

    def export(self, directory):
        directory = Path(directory)
        directory.mkdir(parents=True, exist_ok=True)
        snapshots = {job: self.status(job) for job in self.job_ids}
        events = self.events()
        assert all(s["snapshot_event_seq"] <= len(events) for s in snapshots.values())
        (directory / "snapshots.json").write_text(json.dumps(snapshots, indent=2))
        (directory / "events.jsonl").write_text("".join(json.dumps(e) + "\n" for e in events))
        status, metrics = request(self.scheduler, "/v1/metrics")
        assert status == 200
        (directory / "metrics.json").write_text(json.dumps(metrics, indent=2))
        (directory / "manifests.json").write_text(json.dumps(self.manifests, indent=2))
        (directory / "evidence-boundary.json").write_text(json.dumps({"scheduler_run_id": self.run_id, "last_exported_event_seq": len(events)}))
        return snapshots, events


class HistoryViolation(AssertionError):
    """A saved or live history falsifies a safety invariant (architecture §14)."""


def check_history(manifest_value, snapshot, events, worker_events=()):
    """Check decision order and worker start acknowledgments, never cross-node clocks.

    MS5 speculation: a task may have at most two live owners at once, and only if the second was
    assigned as a marked BACKUP of the live first copy on a different worker session. Exactly one
    success is accepted per task; every other live copy must then be cancelled, and a child may only
    read the winner's exact output objects. MS3 histories (no roles) are checked exactly as before.

    Raises HistoryViolation for any broken invariant, including a missing event that an invariant needs."""
    def require(condition, message):
        if not condition:
            raise HistoryViolation(message)

    all_seqs = [e["scheduler_event_seq"] for e in events]
    require(all_seqs == list(range(1, len(all_seqs) + 1)), "scheduler event sequence has a gap or reordering")
    events = [e for e in events if e.get("job_id") == manifest_value["job_id"]]
    successes, winners, started, assigned, expired, dead = {}, {}, {}, {}, set(), set()
    owners = {}                                   # task -> {attempt_no: worker_session_id} of live copies
    failed, cancelled = set(), set()
    definitions = {t["task_id"]: t for t in manifest_value["tasks"]}
    completed = job_failed = None

    def pop_owner(name, e, what):
        live = owners.get(name, {})
        require(live.get(e["attempt_no"]) == e["worker_session_id"], f"{name} {what} for a non-owner" if what != "success"
                else f"{name} success from a non-owner")
        del live[e["attempt_no"]]
        dead.add((name, e["attempt_no"]))
        return live

    def bound_inputs(name, inputs, where):
        """A copy's parent inputs must be the parent's accepted (winning) output objects, byte for byte."""
        for input_name, binding_value in definitions[name]["inputs"].items():
            parent = binding_value.get("task_id")
            if parent is None or input_name not in inputs:
                continue
            accepted = (winners.get(parent) or {}).get("outputs", {}).get(binding_value["output_name"])
            require(accepted is not None and inputs[input_name] == accepted,
                    f"{name} {where} reads {inputs[input_name].get('key') if inputs[input_name] else None} instead of "
                    f"{parent}'s accepted output (a losing or unaccepted copy's bytes)")

    for e in events:
        name, kind = e.get("task_id"), e["event_type"]
        if kind in ("task_assigned", "task_started", "task_failed", "task_succeeded", "lease_expired", "attempt_cancelled", "task_cancelled"):
            require(name in definitions, f"{kind} for unknown task {name}")
            require(completed is None, f"{kind} for {name} after job_completed")
        if kind == "task_assigned":
            live = owners.setdefault(name, {})
            role = e.get("role") or "ORIGINAL"
            if live:
                require(len(live) == 1, f"three active owners for {name}: at most an original and one backup")
                require(role == "BACKUP", f"two active owners for {name}: the second copy is not a marked backup")
                original = e.get("backup_of_attempt_no")
                require(original in live, f"{name} backup {e['attempt_no']} names attempt {original}, which is not its live copy")
                require(live[original] != e["worker_session_id"], f"{name} backup {e['attempt_no']} runs on the same worker as its original")
            else:
                require(role == "ORIGINAL", f"{name} backup {e['attempt_no']} assigned with no live copy to back up")
            require(name not in successes, f"{name} assigned after its logical success")
            require(name not in failed and name not in cancelled, f"{name} assigned after it failed or was cancelled")
            require((name, e["attempt_no"]) not in assigned, f"{name} attempt number {e['attempt_no']} reused")
            missing = [p for p in definitions[name]["parents"] if p not in successes]
            require(not missing, f"{name} assigned before parents {missing} succeeded")
            if e.get("inputs") is not None:
                bound_inputs(name, e["inputs"], f"attempt {e['attempt_no']}")
            live[e["attempt_no"]] = e["worker_session_id"]
            assigned[(name, e["attempt_no"])] = e["scheduler_event_seq"]
        elif kind == "task_started":
            require((name, e["attempt_no"]) in assigned, f"{name} attempt {e['attempt_no']} started without assignment")
            require(owners.get(name, {}).get(e["attempt_no"]) == e["worker_session_id"], f"{name} started by a non-owner")
            started[e["scheduler_event_seq"]] = (name, e["attempt_no"], e["worker_session_id"])
        elif kind == "task_failed":
            pop_owner(name, e, "failure")
            if e.get("new_state") == "FAILED":
                require(not owners.get(name), f"{name} failed while a copy was still live")
                failed.add(name)
        elif kind == "lease_expired":
            # Expiry releases exactly that copy; it can never act again.
            pop_owner(name, e, "lease expiry")
            expired.add((name, e["attempt_no"]))
            if e.get("new_state") == "FAILED":
                require(not owners.get(name), f"{name} failed while a copy was still live")
                failed.add(name)
        elif kind == "task_succeeded":
            require(name not in successes, f"duplicate logical completion of {name}")
            require((name, e["attempt_no"]) not in expired, f"{name} success from expired attempt {e['attempt_no']}")
            live = pop_owner(name, e, "success")
            report = e.get("report") or {}
            require(report.get("outcome") == "SUCCESS" and (report.get("identity") or {}).get("attempt_no") == e["attempt_no"],
                    f"{name} success without a matching SUCCESS report")
            require((name, e["attempt_no"], e["worker_session_id"]) in started.values(), f"{name} succeeded without an accepted start")
            if "cancelled_attempt_nos" in e:
                require(sorted(e["cancelled_attempt_nos"]) == sorted(live), f"{name} winner left copies {sorted(live)} uncancelled")
            successes[name] = e["scheduler_event_seq"]
            winners[name] = {"attempt_no": e["attempt_no"], "outputs": e.get("outputs") or report.get("outputs") or {}}
        elif kind == "attempt_cancelled":
            require(name in successes, f"{name} attempt {e['attempt_no']} cancelled before any success was accepted")
            require(e.get("winner_attempt_no") == winners[name]["attempt_no"], f"{name} attempt {e['attempt_no']} cancelled for a non-winner")
            pop_owner(name, e, "cancellation")
        elif kind == "task_cancelled":
            require(name not in successes and not owners.get(name), f"{name} cancelled while live or after success")
            cancelled.add(name)
        elif kind == "job_failed":
            require(job_failed is None, "job failed twice")
            require(e.get("failed_task_id") in failed, f"job failed but {e.get('failed_task_id')} never failed")
            job_failed = e["scheduler_event_seq"]
        elif kind == "job_completed":
            require(completed is None, "job completed twice")
            require(job_failed is None, "job completed after it failed")
            require(set(successes) == set(definitions), f"job completed before {sorted(set(definitions) - set(successes))} succeeded")
            completed = e["scheduler_event_seq"]
    for e in worker_events:
        if e.get("job_id") == manifest_value["job_id"] and e["event_type"] == "worker_operation_started":
            ack = e["ack_scheduler_event_seq"]
            require(ack in started, f"worker operation for {e['task_id']} has no acknowledged scheduler start (seq {ack})")
            require(started[ack] == (e["task_id"], e["attempt_no"], e["worker_session_id"]),
                    f"worker operation for {e['task_id']} joined to the wrong scheduler start")
    # A snapshot is atomic at snapshot_event_seq; compare it with the history prefix it covers.
    # (A history exported after the snapshot may legitimately contain later successes of a running job.)
    for name in successes:
        # The winner's command cancels every other live copy atomically, so no export can show one left over.
        require(not owners.get(name), f"{name} still has live copies {sorted(owners.get(name, {}))} after its success")
    covered = snapshot["snapshot_event_seq"]
    require(covered <= len(all_seqs), "snapshot is newer than the exported history")
    states = {n: t["state"] for n, t in snapshot["tasks"].items()}
    require(sum(v == "SUCCEEDED" for v in states.values()) == sum(seq <= covered for seq in successes.values()),
            "snapshot successes disagree with history")
    require((snapshot["state"] == "SUCCEEDED") == (completed is not None and completed <= covered),
            "snapshot job state disagrees with job_completed")
    # MS5 snapshots also record each copy's inputs and the winner: the accepted copy read accepted bytes.
    for n, t in snapshot["tasks"].items():
        winner = t.get("winner_attempt_no")
        if winner is not None and n in winners and successes[n] <= covered:
            require(winner == winners[n]["attempt_no"], f"snapshot winner of {n} disagrees with history")
        for a in t.get("attempts", []):
            if a.get("inputs") is not None and a.get("state") == "SUCCEEDED":
                bound_inputs(n, a["inputs"], f"snapshot attempt {a['identity']['attempt_no']}")
