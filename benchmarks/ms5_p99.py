"""MS5 plot twist: paired job-completion p99, healthy fleet versus a fleet with one 5x-slow worker.

The measurement runs inside the cluster as tests/benchmark/test_ms5_p99.py (the services are only
reachable there). That test writes one p99-fleet.json per fleet; this module holds the workload
generator, the scoring rule and the evidence compaction, and can rescore copied-out results:

    python -m benchmarks.ms5_p99 <run directory containing */p99-fleet.json>

Scoring (MS5 plan, p. 5): every planned measured job must complete exactly once. Job time is the
scheduler's completion time minus its acceptance time (monotonic clock, snapshot *_elapsed_ns).
Each fleet's times are sorted and p99 is the value at rank ceil(0.99 x count), counting from 1.
The fleets pass only if slow-fleet p99 / healthy-fleet p99 <= 1.25 before rounding. A missing,
failed, duplicated or timed-out job invalidates the comparison.
"""
import hashlib
import json
import math
import random
import sys
from pathlib import Path

TARGET = 1.25
DELAYS_MS = (300, 600, 900)


def nearest_rank(values, fraction=0.99):
    """The smallest sample with at least `fraction` of the samples at or below it (rank ceil(f*n), from 1)."""
    if not values:
        return None
    ordered = sorted(values)
    return ordered[math.ceil(fraction * len(ordered)) - 1]


def structure(manifest):
    """Digest of a manifest without its job id: equal digests mean the same work in both fleets."""
    body = {k: v for k, v in manifest.items() if k != "job_id"}
    return hashlib.sha256(json.dumps(body, sort_keys=True).encode()).hexdigest()


def workload(seed, trial, count, rate, make_task, make_binding, make_manifest):
    """A seeded open-loop mix of chains and fork/joins. The same (seed, trial) gives both fleets the
    same jobs, task durations and arrival offsets. Chains A->B->C->D give the final value 4; fork/joins
    A->{B,C,D}->E give 6."""
    rng = random.Random(seed * 1000 + trial)
    jobs, offset = [], 0.0
    for _ in range(count):
        kind = rng.choice(["chain", "forkjoin"])
        delays = [rng.choice(DELAYS_MS) for _ in range(5)]
        tasks = [make_task("A", value=1, delay_ms=delays[0])]
        if kind == "chain":
            for i, (parent, name) in enumerate(zip("ABC", "BCD"), start=1):
                tasks.append(make_task(name, "fixture_add", [parent], {"value": make_binding(parent)}, amount=1, delay_ms=delays[i]))
            expected = b"4"
        else:
            for i, name in enumerate("BCD", start=1):
                tasks.append(make_task(name, "fixture_add", ["A"], {"value": make_binding("A")}, amount=1, delay_ms=delays[i]))
            tasks.append(make_task("E", "fixture_sum", list("BCD"), {n: make_binding(n) for n in "BCD"}, delay_ms=delays[4]))
            expected = b"6"
        offset += rng.expovariate(rate)
        manifest = make_manifest(tasks)
        jobs.append({"offset_s": round(offset, 6), "kind": kind, "manifest": manifest,
                     "structure_sha256": structure(manifest), "expected_result": expected.decode()})
    return jobs


def score(fleets, target=TARGET):
    """Pair the fleet results by trial and score each pair and the pooled comparison."""
    problems, trials = [], {}
    for f in fleets:
        trials.setdefault(f["trial"], {})[f["fleet"]] = f
        for issue in f.get("problems", []):
            problems.append(f"trial {f['trial']} {f['fleet']}: {issue}")
    pairs, pooled = [], {"healthy": [], "slow": []}
    for trial in sorted(trials):
        pair = trials[trial]
        if set(pair) != {"healthy", "slow"}:
            problems.append(f"trial {trial}: missing fleet {sorted({'healthy', 'slow'} - set(pair))}")
            continue
        h, s = pair["healthy"], pair["slow"]
        if [j["structure_sha256"] for j in h["jobs"]] != [j["structure_sha256"] for j in s["jobs"]]:
            problems.append(f"trial {trial}: the fleets ran different workloads")
        times = {}
        for name, fleet in pair.items():
            measured = [j for j in fleet["jobs"] if not j["warmup"]]
            times[name] = [j["duration_ns"] for j in measured if j.get("duration_ns") is not None]
            pooled[name] += times[name]
        hp, sp = nearest_rank(times["healthy"]), nearest_rank(times["slow"])
        pairs.append({"trial": trial, "order": [h["order_index"], s["order_index"]],
                      "healthy": {"count": len(times["healthy"]), "p99_ns": hp, "p50_ns": nearest_rank(times["healthy"], 0.5)},
                      "slow": {"count": len(times["slow"]), "p99_ns": sp, "p50_ns": nearest_rank(times["slow"], 0.5)},
                      "ratio": sp / hp if hp and sp else None})
    hp, sp = nearest_rank(pooled["healthy"]), nearest_rank(pooled["slow"])
    result = {"target_ratio": target, "rule": "nearest rank ceil(0.99 n); ratio = slow p99 / healthy p99, unrounded",
              "pairs": pairs,
              "pooled": {"healthy": {"count": len(pooled["healthy"]), "p99_ns": hp},
                         "slow": {"count": len(pooled["slow"]), "p99_ns": sp},
                         "ratio": sp / hp if hp and sp else None},
              "problems": problems, "valid": not problems and bool(pairs)}
    ratio = result["pooled"]["ratio"]
    result["passed"] = result["valid"] and ratio is not None and ratio <= target and all(
        p["ratio"] is not None for p in pairs)
    return result


def table(result):
    ms = lambda ns: "n/a" if ns is None else f"{ns / 1e6:.1f}"
    lines = ["| trial | healthy n | healthy p99 ms | slow n | slow p99 ms | ratio |", "|---|---|---|---|---|---|"]
    for p in result["pairs"]:
        lines.append(f"| {p['trial']} | {p['healthy']['count']} | {ms(p['healthy']['p99_ns'])} | {p['slow']['count']} | "
                     f"{ms(p['slow']['p99_ns'])} | {p['ratio']:.4f} |" if p["ratio"] else f"| {p['trial']} | invalid |")
    q = result["pooled"]
    lines.append(f"| pooled | {q['healthy']['count']} | {ms(q['healthy']['p99_ns'])} | {q['slow']['count']} | "
                 f"{ms(q['slow']['p99_ns'])} | {q['ratio']:.4f} |" if q["ratio"] else "| pooled | invalid |")
    verdict = "PASS" if result["passed"] else ("FAIL" if result["valid"] else "INVALID")
    lines.append("")
    lines.append(f"Verdict: **{verdict}** (target ratio <= {result['target_ratio']}).")
    for issue in result["problems"]:
        lines.append(f"- problem: {issue}")
    return "\n".join(lines) + "\n"


def compact(root):
    """Shrink a finished benchmark run so Hokea can copy it out of the runner Pod.

    A full run (six fleets of ten workers) is too large for the copy-out, which failed once with
    "unexpected EOF". Nothing unique is dropped, and every step is listed in <root>/compacted.json:
    - `runtime/` scratch folders are removed (they are never kept as evidence);
    - Hokea's `hokea/<role>/events/*.raw` files are removed only if byte-identical to `<role>.jsonl`;
    - `worker-*.jsonl` and `scheduler.jsonl` are gzipped (`scheduler.jsonl` holds the same events as
      `events.jsonl`, which stays plain, as do snapshots, manifests, metrics and p99-*.json).
    Each original file's size and SHA-256 are recorded, so a decompressed log can be verified.
    """
    import gzip
    import shutil
    root = Path(root)
    record = {"removed_runtime": [], "removed_duplicates": [], "gzipped": []}
    for test_dir in sorted(p for p in root.iterdir() if p.is_dir()):
        runtime = test_dir / "runtime"
        if runtime.is_dir():
            shutil.rmtree(runtime)
            record["removed_runtime"].append(runtime.relative_to(root).as_posix())
        for raw in sorted(test_dir.glob("hokea/*/events/*.raw")):
            twin = test_dir / (raw.parents[1].name + ".jsonl")
            data = raw.read_bytes()
            if twin.is_file() and twin.read_bytes() == data:
                record["removed_duplicates"].append({"path": raw.relative_to(root).as_posix(),
                                                     "identical_to": twin.relative_to(root).as_posix(),
                                                     "bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()})
                raw.unlink()
        for log in sorted(test_dir.glob("worker-*.jsonl")) + [test_dir / "scheduler.jsonl"]:
            if log.is_file():
                data = log.read_bytes()
                log.with_name(log.name + ".gz").write_bytes(gzip.compress(data, 9, mtime=0))
                record["gzipped"].append({"path": log.relative_to(root).as_posix(), "bytes": len(data),
                                          "sha256": hashlib.sha256(data).hexdigest()})
                log.unlink()
    (root / "compacted.json").write_text(json.dumps(record, indent=2))
    return record


def main(directory):
    root = Path(directory)
    fleets = [json.loads(p.read_text()) for p in sorted(root.rglob("p99-fleet.json"))]
    result = score(fleets)
    print(json.dumps(result, indent=2))
    print(table(result))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
