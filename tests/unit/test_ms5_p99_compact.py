"""The p99 benchmark's evidence compaction drops only exact duplicates and scratch, and keeps every log recoverable."""
import gzip
import hashlib
import json

from benchmarks.ms5_p99 import compact


def test_compaction_keeps_every_log_recoverable_and_drops_only_exact_duplicates(tmp_path):
    fleet = tmp_path / "test_fleet[trial1-slow]"
    (fleet / "runtime" / "worker-1").mkdir(parents=True)
    (fleet / "runtime" / "worker-1" / "compose.yaml").write_text("scratch")
    for role, body in {"worker-1": b'{"event_type":"work_claim"}\n' * 50, "scheduler": b'{"e":1}\n' * 20}.items():
        (fleet / f"{role}.jsonl").write_bytes(body)
        (fleet / "hokea" / role / "events").mkdir(parents=True)
        (fleet / "hokea" / role / "events" / "node-1.raw").write_bytes(body)
    (fleet / "hokea" / "artifact-store" / "events").mkdir(parents=True)
    (fleet / "hokea" / "artifact-store" / "events" / "node-1.raw").write_bytes(b"only here\n")   # no identical twin
    (fleet / "artifact-store.jsonl").write_bytes(b"")
    kept = {"events.jsonl": b'{"scheduler_event_seq":1}\n', "snapshots.json": b"{}", "p99-fleet.json": b"{}",
            "hokea/metadata.json": b"{}"}
    for name, body in kept.items():
        (fleet / name).write_bytes(body)
    originals = {name: (fleet / name).read_bytes() for name in ("worker-1.jsonl", "scheduler.jsonl")}

    record = compact(tmp_path)

    assert not (fleet / "runtime").exists()
    assert not (fleet / "hokea/worker-1/events/node-1.raw").exists()
    assert not (fleet / "hokea/scheduler/events/node-1.raw").exists()
    assert (fleet / "hokea/artifact-store/events/node-1.raw").read_bytes() == b"only here\n"
    for name, body in kept.items():
        assert (fleet / name).read_bytes() == body
    for name, body in originals.items():
        assert not (fleet / name).exists()
        assert gzip.decompress((fleet / (name + ".gz")).read_bytes()) == body
        entry = next(e for e in record["gzipped"] if e["path"].endswith(name))
        assert entry["sha256"] == hashlib.sha256(body).hexdigest() and entry["bytes"] == len(body)
    assert json.loads((tmp_path / "compacted.json").read_text()) == record
    assert len(record["removed_duplicates"]) == 2 and record["removed_runtime"] == ["test_fleet[trial1-slow]/runtime"]
