"""Summarize §4.5.5 load runs into one markdown table. Usage: summarize.py <runs-dir> <label-prefix>..."""
import json, re, sys
from pathlib import Path

runs = Path(sys.argv[1])
rows = []
for prefix in sys.argv[2:]:
    for d in sorted(runs.glob(prefix + "*")):
        if not (d / "result.json").exists():
            continue
        r = json.loads((d / "result.json").read_text())
        meta = json.loads((d / "meta.json").read_text())
        s = json.loads((d / "scheduler-summary.json").read_text())
        heap = re.search(r"-Xmx(\S+)", meta["service_jvm_flags"]).group(1)
        rss = ""
        if (d / "rss.txt").exists():
            m = re.search(r"VmHWM:\s+(\d+)", (d / "rss.txt").read_text())
            rss = f"{int(m.group(1)) / 1024:.0f}" if m else ""
        live = ""
        if (d / "gc.log").exists():
            # Largest heap still in use right after a full collection: the live set.
            after = [int(x) for x in re.findall(r"Pause Full \([^)]*\) \d+M->(\d+)M", (d / "gc.log").read_text())]
            live = str(max(after)) if after else ""
        p, g, rt, cc = r["progress"], r["renewal_gap_ms"], r["round_trip_ms"], r["client_counts"]
        shed = sum(v for k, v in cc.items() if "_503" in k)
        lease = r["config"]["lease_ms"]
        rows.append([d.name, meta["code"], meta["commit"], heap, f"{lease / 1000:g} s",
                     "yes" if p["completed"] else "NO", f"{p['wall_s']:.1f}", str(s["lease_expired_events"]),
                     f"{g['p99']:.0f} / {g['max']:.0f}", f"{g['max'] / lease:.2f}",
                     f"{rt['heartbeat']['p50']:.1f} / {rt['heartbeat']['p99']:.1f} / {rt['heartbeat']['max']:.0f}",
                     f"{rt['metrics']['p50']:.1f} / {rt['metrics']['p99']:.1f} / {rt['metrics']['max']:.0f}",
                     str(shed), str(s["oom"]), live, rss])
head = ["run", "code", "commit", "heap", "lease", "all 8,000 done", "wall s", "leases expired",
        "renewal gap p99 / max ms", "max gap ÷ lease", "heartbeat RTT p50 / p99 / max ms",
        "metrics RTT p50 / p99 / max ms", "503 OVERLOADED", "OOM lines", "live heap after full GC MB", "peak RSS MB"]
print("| " + " | ".join(head) + " |")
print("|" + "---|" * len(head))
for row in rows:
    print("| " + " | ".join(row) + " |")
