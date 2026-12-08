"""Print the timeline of one speculative race from saved test evidence.

Usage: python3 -m tests.harness.race_trace <test-evidence-directory> [--task X]

Reads only `events.jsonl` and `worker-*.jsonl` (standard library only) and prints a
Markdown table: milliseconds since the job was accepted, the event, the task and attempt,
the copy's role, which worker it ran on, and the detail that matters for the race.
Without --task it picks the first task that received a BACKUP assignment.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

SHOWN = {
    "job_submitted", "task_ready", "task_assigned", "task_started", "speculation_triggered",
    "task_succeeded", "completion_duplicate", "attempt_cancelled", "dependency_satisfied",
    "attempt_stop_sent", "worker_stop_confirmed", "lease_expired", "task_failed", "job_completed",
}


def _lines(path: Path) -> list[dict]:
    if not path.is_file():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def workers(directory: Path) -> dict[str, str]:
    """Map worker_session_id to the worker's log name (worker-1, worker-2, ...)."""
    names = {}
    for path in sorted(directory.glob("worker-*.jsonl")):
        for event in _lines(path):
            if event.get("event_type") == "worker_session_started":
                names[event["worker_session_id"]] = path.stem
    return names


def _short(key: str | None) -> str:
    """Shorten an object key to its task and attempt: runs/.../tasks/X/attempts/2/value -> X/2."""
    if not key:
        return ""
    parts = key.split("/")
    try:
        return f"{parts[parts.index('tasks') + 1]}/{parts[parts.index('attempts') + 1]}"
    except (ValueError, IndexError):
        return key


def detail(event: dict) -> str:
    kind = event["event_type"]
    if kind == "speculation_triggered":
        return (f"running {event['running_ns'] / 1e6:.0f} ms > threshold {event['threshold_ns'] / 1e6:.0f} ms "
                f"({event.get('basis', '').lower()}, {event.get('samples', 0)} samples)")
    if kind == "task_assigned":
        text = f"backup of attempt {event['backup_of_attempt_no']}" if event.get("role") == "BACKUP" else ""
        inputs = ", ".join(f"{name} = {_short(ref.get('key'))}" for name, ref in (event.get("inputs") or {}).items())
        return "; ".join(part for part in (text, f"reads {inputs}" if inputs else "") if part)
    if kind == "task_succeeded":
        return (f"accepted; winner attempt {event.get('winner_attempt_no')}, "
                f"cancels {event.get('cancelled_attempt_nos') or []}")
    if kind == "attempt_cancelled":
        return f"{event.get('reason', '')}, ran {event.get('running_ns', 0) / 1e6:.0f} ms"
    if kind == "dependency_satisfied":
        return f"parent {event['parent_id']} attempt {event['parent_attempt_no']}"
    if kind == "attempt_stop_sent":
        return f"STOP via {event.get('via')}"
    if kind == "worker_stop_confirmed":
        return (f"interrupted={event.get('interrupted')}, child processes alive {event.get('child_processes_alive')}, "
                f"stop latency {event.get('stop_latency_ns', 0) / 1e6:.1f} ms")
    if kind == "completion_duplicate":
        return "late report answered from the saved receipt"
    if kind == "job_completed":
        return event.get("state", "")
    return ""


def trace(directory: Path, task: str | None = None) -> list[dict]:
    events = [e for e in _lines(directory / "events.jsonl") if e.get("producer", "scheduler") == "scheduler"]
    if task is None:
        task = next((e["task_id"] for e in events
                     if e["event_type"] == "task_assigned" and e.get("role") == "BACKUP"), None)
    if task is None:
        raise SystemExit(f"{directory}: no BACKUP assignment in events.jsonl")
    job = next(e["job_id"] for e in events if e.get("task_id") == task)
    start = next(e["elapsed_ns"] for e in events if e["event_type"] == "job_submitted" and e["job_id"] == job)
    names = workers(directory)
    rows = []
    for event in events:
        if event["event_type"] not in SHOWN or event.get("job_id") != job:
            continue
        rows.append({
            "ms": (event["elapsed_ns"] - start) / 1e6,
            "seq": event["scheduler_event_seq"],
            "event": event["event_type"],
            "task": event.get("task_id") or "",
            "attempt": event.get("attempt_no") or "",
            "role": event.get("role") or "",
            "worker": names.get(event.get("worker_session_id") or "", (event.get("worker_session_id") or "")[:8]),
            "detail": detail(event),
        })
    return rows


def markdown(rows: list[dict]) -> str:
    out = ["| ms | seq | event | task | attempt | role | worker | detail |", "|---:|---:|---|---|---|---|---|---|"]
    for row in rows:
        out.append(f"| {row['ms']:.0f} | {row['seq']} | `{row['event']}` | {row['task']} | {row['attempt']} | "
                   f"{row['role'].lower()} | {row['worker']} | {row['detail']} |")
    return "\n".join(out)


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("directory", type=Path)
    parser.add_argument("--task")
    args = parser.parse_args(argv)
    print(markdown(trace(args.directory, args.task)))


if __name__ == "__main__":
    main()
