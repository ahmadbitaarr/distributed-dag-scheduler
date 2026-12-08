"""Build a small flat ConfigMap payload for the course `hokea test` runner.

This does not contact Docker, Kubernetes, a registry, or GitHub. Correctness tests
are shipped byte-for-byte and imported, never copied into a second oracle.
"""
import argparse
import base64
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BUDGET = 900_000  # Pinned hokea.runner.CONFIGMAP_BUDGET, text bytes on the wire.
COMMON = [
    "tests/__init__.py", "tests/conftest.py", "tests/harness/__init__.py",
    "tests/harness/api.py", "tests/harness/runtime.py", "tests/harness/netfault.py", "tests/harness/hokea_adapter.py",
    "tests/harness/check_evidence.py", "deploy/hokea/HOKEA_API_SHA256.json",
]
# The checker tests read the MS3 sample export and the MS5 sample races. A trailing slash ships every file below it.
SAMPLE_HISTORY = ["results/handoffs/step-08/sample-history/", "tests/unit/ms5_sample_history/"]
# MS5: every correctness test that runs through the Hokea adapter. Excluded, because Kubernetes cannot
# do them or the payload cannot carry them: per-link network faults (native FaultProxy), SIGSTOP pauses,
# scheduler restarts, the 1.5 MB video fixture and the local Java client tests.
SUITES = {
    "core": {
        "files": COMMON + SAMPLE_HISTORY + [
            "tests/faults/test_worker_crash.py", "tests/faults/test_crash_rerun_bounded.py", "tests/faults/test_lease_faults.py",
            "tests/integration/test_functional_workload.py", "tests/integration/test_hokea_smoke.py",
            "tests/integration/test_api.py", "tests/integration/test_system.py",
            "tests/integration/test_ms5_runtime.py", "tests/integration/test_ms5_protocol.py", "tests/integration/test_ms5_team1.py",
            "tests/unit/__init__.py", "tests/unit/test_history_checks.py",
            "workloads/functional/functional.json", "workloads/functional/expected.json",
        ],
        "entry": '''"""Import the project's own tests unchanged; no Hokea-specific assertions."""
from tests.integration.test_hokea_smoke import test_service_exchange
from tests.integration.test_functional_workload import test_committed_functional_workload
from tests.faults.test_worker_crash import test_worker_crash_reassignment
from tests.faults.test_crash_rerun_bounded import test_dead_worker_task_rerun_within_budget
from tests.faults.test_lease_faults import (test_crash_at_each_attempt_stage_is_recovered,
    test_restarted_worker_is_a_new_session_and_the_old_identity_stays_dead, test_slow_worker_with_heartbeats_keeps_its_task)
from tests.integration.test_api import *
from tests.integration.test_system import *
del test_video_pipeline          # needs the 1.5 MB sample video, which exceeds the payload budget
from tests.integration.test_ms5_runtime import *
from tests.integration.test_ms5_protocol import *
from tests.integration.test_ms5_team1 import *
from tests.unit.test_history_checks import *
''',
        "environment": {},
    },
    "benchmark": {
        "files": COMMON + ["benchmarks/__init__.py", "benchmarks/ms5_p99.py", "tests/benchmark/test_ms5_p99.py"],
        "entry": '''"""MS5 paired p99 benchmark: calibration, alternating healthy/slow fleets, then scoring."""
from tests.benchmark.test_ms5_p99 import *
''',
        "environment": {"MS5_P99": "1"},
    },
    "ms3": {
        "files": COMMON + [
            "tests/faults/test_worker_crash.py", "tests/faults/test_crash_rerun_bounded.py",
            "tests/integration/test_functional_workload.py", "tests/integration/test_hokea_smoke.py",
            "workloads/functional/functional.json", "workloads/functional/expected.json",
        ],
        "entry": '''"""Import the accepted oracles; no Hokea-specific scheduling assertions."""
from tests.integration.test_hokea_smoke import test_service_exchange
from tests.integration.test_functional_workload import test_committed_functional_workload
from tests.faults.test_worker_crash import test_worker_crash_reassignment
from tests.faults.test_crash_rerun_bounded import test_dead_worker_task_rerun_within_budget
''',
        "environment": {},
    },
}
FILES = SUITES["ms3"]["files"]

BOOTSTRAP = '''"""Unpack exact project bytes inside Hokea's writable /project."""
import base64
import hashlib
import json
import os
import sys
from pathlib import Path

here = Path(__file__).resolve().parent
payload = json.loads((here / "payload.json").read_text())
project = here / "_project"
for name, item in payload["files"].items():
    relative = Path(name)
    if relative.is_absolute() or ".." in relative.parts:
        raise RuntimeError("Unsafe payload path")
    raw = base64.b64decode(item["base64"], validate=True)
    if hashlib.sha256(raw).hexdigest() != item["sha256"]:
        raise RuntimeError("Payload checksum mismatch: " + name)
    path = project / relative
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(raw)
sys.path.insert(0, str(project))
os.environ.update(payload["environment"])
if "--collect-only" in sys.argv or "--co" in sys.argv:
    # Collection does not execute the fault oracle. Execution requires zero XFAILs since MS3.
    os.environ.pop("MS2_REQUIRE_XFAIL", None)
os.environ["MS2_EVIDENCE_DIR"] = str(here / "runs")
pytest_plugins = ["tests.conftest"]
'''
ENTRY = SUITES["ms3"]["entry"]
INI = '''[pytest]
testpaths = test_entry.py
addopts = -ra --strict-markers
xfail_strict = true
markers =
    faults: fault-injection tests (crash, restart, pause, message loss/delay/duplication, partition)
'''


def build(output, images, source_revision, *, root=ROOT, allow_preloaded_tags=False, suite="ms3", environment=None):
    if not source_revision or any(c.isspace() for c in source_revision):
        raise ValueError("A nonempty source identifier without whitespace is required")
    chosen = SUITES[suite]
    env = {"MS2_BACKEND": "hokea", "MS2_HOKEA_RUNTIME": "kubernetes",
           "MS2_REQUIRE_XFAIL": "0", "MS2_SOURCE_REV": source_revision, **chosen["environment"], **(environment or {})}
    for role in ["scheduler", "artifact-store", "worker"]:
        image = images[role]
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9./_:@-]*", image):
            raise ValueError("Invalid image reference")
        if not allow_preloaded_tags and not re.fullmatch(r".+@sha256:[0-9a-f]{64}", image):
            raise ValueError("Use immutable image digests or explicitly acknowledge staff-preloaded tags")
        env["MS2_HOKEA_" + role.upper().replace("-", "_") + "_IMAGE"] = image
    files = {}
    names = []
    for entry in chosen["files"]:
        if entry.endswith("/"):
            names += sorted(path.relative_to(root).as_posix() for path in (Path(root) / entry).rglob("*")
                            if path.is_file() and "__pycache__" not in path.parts)
        else:
            names.append(entry)
    for name in names:
        raw = (Path(root) / name).read_bytes()
        files[name] = {"sha256": hashlib.sha256(raw).hexdigest(), "base64": base64.b64encode(raw).decode()}
    payload = json.dumps({"schema_version": 1, "environment": env, "files": files}, sort_keys=True, indent=2)
    shipped = {"payload.json": payload, "conftest.py": BOOTSTRAP, "test_entry.py": chosen["entry"], "pytest.ini": INI}
    size = sum(len(text.encode()) for text in shipped.values())
    if size > BUDGET:
        raise ValueError(f"Runner package costs {size} bytes; pinned ConfigMap budget is {BUDGET}")
    output = Path(output)
    output.mkdir(parents=True, exist_ok=False)  # Never replace a prior package/run.
    for name, content in shipped.items():
        (output / name).write_text(content)
    return {"bytes": size, "budget": BUDGET, "files": sorted(shipped), "source_revision": source_revision,
            "suite": suite, "environment": env}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--source-revision", required=True)
    parser.add_argument("--scheduler-image", required=True)
    parser.add_argument("--artifact-store-image", required=True)
    parser.add_argument("--worker-image", required=True)
    parser.add_argument("--allow-preloaded-tags", action="store_true")
    parser.add_argument("--suite", choices=sorted(SUITES), default="ms3",
                        help="ms3: the four MS3 cluster tests; core: every Hokea-compatible MS3+MS5 test; benchmark: MS5 p99")
    parser.add_argument("--env", action="append", default=[], metavar="NAME=VALUE",
                        help="extra runner environment, e.g. MS5_P99_JOBS=20 for a pilot")
    args = parser.parse_args()
    result = build(args.out, {role: getattr(args, role.replace("-", "_") + "_image")
        for role in ["scheduler", "artifact-store", "worker"]}, args.source_revision,
        allow_preloaded_tags=args.allow_preloaded_tags, suite=args.suite,
        environment=dict(item.split("=", 1) for item in args.env))
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
