#!/usr/bin/env bash
# One §4.5.5 arm, natively in WSL. Usage: run-arm.sh <label> <old|new> <lease_ms> <workers> <observers> <jobs> <per_job> <delay_ms> <obs_ms>
set -euo pipefail
label=$1 code=$2 lease=$3 workers=$4 observers=$5 jobs=$6 perjob=$7 delay=$8 obsms=$9
J=$HOME/jdk-21/bin/java; B=$HOME/b455; JARS=$B/jars/$code; D=$B/runs/$label
rm -rf "$D"; mkdir -p "$D/objects"
FLAGS="-Xms32m -Xmx${XMX:-128m} -XX:ActiveProcessorCount=1"   # the service limits tests/harness/runtime.py uses (XMX overrides for diagnosis)
SFLAGS="$FLAGS ${GCLOG:+-Xlog:gc:file=$D/gc.log}"
SP=18080 AP=18081
PORT=$AP DATA_DIR=$D/objects $J $FLAGS -jar $JARS/artifact-store-0.2.0.jar >"$D/artifact-store.log" 2>&1 & ap=$!
PORT=$SP ARTIFACT_BASE_URL=http://127.0.0.1:$AP LEASE_TIMEOUT_MS=$lease LEASE_SCAN_MS=100 $J $SFLAGS -jar $JARS/scheduler-0.2.0.jar >"$D/scheduler.log" 2>&1 & sp=$!
cleanup() { kill $sp $ap 2>/dev/null || true; wait $sp $ap 2>/dev/null || true; }
trap cleanup EXIT
for i in $(seq 1 100); do curl -fs http://127.0.0.1:$SP/v1/health >/dev/null && curl -fs http://127.0.0.1:$AP/health >/dev/null 2>&1 && break || sleep 0.2; done
curl -fs http://127.0.0.1:$SP/v1/health >"$D/health.json"
cat >"$D/meta.json" <<EOF
{"label":"$label","code":"$code","commit":"$(cat $JARS/COMMIT)","lease_ms":$lease,"service_jvm_flags":"$FLAGS","java":"$($J -version 2>&1 | head -1 | tr -d '"')","nproc":$(nproc),"started_utc":"$(date -u +%FT%TZ)"}
EOF
$J -Xmx384m -cp $JARS/scheduler-0.2.0.jar $B/LoadGen.java http://127.0.0.1:$SP http://127.0.0.1:$AP \
  $workers $observers $jobs $perjob $delay $obsms "$D/result.json" 900 >"$D/loadgen.log" 2>&1 || echo "loadgen exit $?"
grep -E "VmHWM|VmRSS" /proc/$sp/status >"$D/rss.txt" 2>/dev/null || true
if [ -n "${HEAPDIAG:-}" ]; then $HOME/jdk-21/bin/jcmd $sp GC.class_histogram 2>&1 | head -40 >"$D/histogram.txt"; $HOME/jdk-21/bin/jcmd $sp GC.heap_info >"$D/heap.txt" 2>&1; fi
cleanup; trap - EXIT
expired=$(grep -c '"event_type":"lease_expired"' "$D/scheduler.log" || true)
echo "{\"lease_expired_events\":$expired,\"scheduler_log_lines\":$(wc -l <"$D/scheduler.log"),\"server_errors\":$(grep -c server_error "$D/scheduler.log" || true),\"oom\":$(grep -c OutOfMemory "$D/scheduler.log" || true)}" >"$D/scheduler-summary.json"
echo "== $label"; cat "$D/scheduler-summary.json"; echo; paste -sd' ' "$D/rss.txt"
python3 - "$D/result.json" <<'PY'
import json,sys
r=json.load(open(sys.argv[1]))
p=r["progress"];g=r["renewal_gap_ms"];rt=r["round_trip_ms"]
print(f"done={p['completed']} accepted={p['accepted_successes']} wall={p['wall_s']:.1f}s ideal={p['ideal_wall_s']:.0f}s tps={p['tasks_per_s']:.1f} stall={p['longest_gap_between_successes_ms']:.0f}ms")
print(f"renewal gap ms p50={g.get('p50')} p99={g.get('p99')} max={g.get('max')}  hb rtt p99={rt['heartbeat']['p99']} max={rt['heartbeat']['max']}  metrics rtt p99={rt.get('metrics',{}).get('p99')} max={rt.get('metrics',{}).get('max')}")
print("counts", {k:v for k,v in r["client_counts"].items() if k!="renewals" and k!="empty_claims"}, "expired(sched)=", r["scheduler_counters"].get("expired_attempts"))
PY
