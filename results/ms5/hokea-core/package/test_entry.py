"""Import the project's own tests unchanged; no Hokea-specific assertions."""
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
