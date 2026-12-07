package edu.vt.dag;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static edu.vt.dag.Model.*;

/**
 * MS5 speculation, winner choice, stop instruction and failure handling, on an injected clock.
 * Every case in the MS5 plan's "Tests required before accepting the change" table has a test here;
 * the history checker and the live runtime tests cover the same cases end to end.
 */
class SpeculationTest {
    static final long SEC = TimeUnit.SECONDS.toNanos(1), LEASE = 5 * SEC, FALLBACK = 2 * SEC;
    final AtomicLong time = new AtomicLong();
    SchedulerCore core = make(2, 0);

    SchedulerCore make(int maxBackups, int maxFailures) {
        var settings = SchedulerCore.Settings.ms3(LEASE).withMaxTaskFailures(maxFailures)
            .withSpeculation(1.5, TimeUnit.MILLISECONDS.toNanos(100), FALLBACK, 3, maxBackups);
        return new SchedulerCore(new MemoryStateStore(), time::get, settings);
    }
    static TaskSpec write(String name) { return new TaskSpec(name, "fixture_write", new Parameters(3L, null, 100, null), List.of(), Map.of(), List.of("value")); }
    static TaskSpec add(String name, String parent) {
        return new TaskSpec(name, "fixture_add", new Parameters(null, 4L, 100, null), List.of(parent), Map.of("value", new Binding(null, parent, "value")), List.of("value"));
    }
    Manifest manifest(TaskSpec... tasks) {
        return new Manifest(1, UUID.randomUUID(), List.of(tasks), Map.of("result", new OutputBinding(tasks[tasks.length - 1].task_id(), "value")));
    }
    UUID submit(Manifest m) { core.submit(new Submission(core.runId(), m)); return m.job_id(); }
    UUID chain() { return submit(manifest(write("X"), add("Y", "X"))); }
    Assignment claim(UUID session) { return core.claim(new Claim(core.runId(), session, UUID.randomUUID())); }
    /** Distinguishable outputs: the digest encodes which attempt produced the bytes. */
    static Artifact output(Assignment a) { return new Artifact(a.output_prefix() + "value", 1, String.format("%064x", a.identity().attempt_no()), "application/json"); }
    static Report success(Assignment a) { return new Report(a.identity(), "SUCCESS", Map.of("value", output(a)), null); }
    static Report failure(Assignment a, boolean retryable) { return new Report(a.identity(), "FAILURE", Map.of(), new Failure("TEST", "controlled", retryable)); }
    void advance(long ns) { time.addAndGet(ns); }
    @SuppressWarnings("unchecked") Map<String, Object> taskSnap(UUID job, String name) { return (Map<String, Object>) ((Map<?, ?>) core.snapshot(job).get("tasks")).get(name); }
    @SuppressWarnings("unchecked") List<Map<String, Object>> attempts(UUID job, String name) { return (List<Map<String, Object>>) taskSnap(job, name).get("attempts"); }
    List<String> attemptStates(UUID job, String name) { return attempts(job, name).stream().map(a -> a.get("state").toString()).toList(); }
    @SuppressWarnings("unchecked") List<Map<String, Object>> events() {
        var all = new ArrayList<Map<String, Object>>(); long after = 0; boolean more = true;
        while (more) { var p = core.events(after, 1000); all.addAll((List<Map<String, Object>>) p.get("events"));
            after = ((Number) p.get("next_after")).longValue(); more = (boolean) p.get("has_more"); }
        return all;
    }
    List<Map<String, Object>> events(String type) { return events().stream().filter(e -> type.equals(e.get("event_type"))).toList(); }
    long counter(String name) { return (Long) ((Map<?, ?>) core.metrics().get("counters")).get(name); }
    String code(Runnable r) { return assertThrows(ApiException.class, r::run).code; }

    final UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
    /** X runs on session a past the fallback threshold; session b then gets the backup. Returns {original, backup}. */
    Assignment[] race() {
        var original = claim(a); core.start(original.identity());
        advance(FALLBACK);
        var backup = claim(b);
        assertNotNull(backup, "an idle worker gets a backup once the threshold has passed");
        core.start(backup.identity());
        return new Assignment[]{original, backup};
    }

    // ---- when a task takes too long ----

    @Test void noBackupBeforeTheThresholdAndOneAtIt() {
        var job = chain();
        var original = claim(a); core.start(original.identity());
        advance(FALLBACK - 1);
        assertNull(claim(b), "below the threshold an idle worker stays idle");
        advance(1);
        var backup = claim(b);
        assertEquals(2, backup.identity().attempt_no());
        assertEquals("X", backup.identity().task_id());
        assertEquals(original.inputs(), backup.inputs());
        assertNotEquals(original.output_prefix(), backup.output_prefix(), "each copy writes under its own attempt prefix");
        var trigger = events("speculation_triggered").getFirst();
        assertEquals("FALLBACK", trigger.get("basis"));
        assertEquals(FALLBACK, trigger.get("threshold_ns"));
        assertEquals(FALLBACK, trigger.get("running_ns"));
        var assigned = events("task_assigned").getLast();
        assertEquals(AttemptRole.BACKUP, assigned.get("role"));
        assertEquals(1, assigned.get("backup_of_attempt_no"));
        assertEquals(a, assigned.get("backup_of_worker_session_id"));
        var spec = (Map<?, ?>) taskSnap(job, "X").get("speculation");
        assertEquals(FALLBACK, spec.get("threshold_ns"));
        assertEquals(List.of(a, b), taskSnap(job, "X").get("owners"));
        assertEquals(List.of("ORIGINAL", "BACKUP"), attempts(job, "X").stream().map(x -> x.get("role").toString()).toList());
        assertEquals(0, events("task_retried").size(), "a backup is a concurrent copy, not a retry");
    }

    @Test void thresholdComesFromTheMedianOfComparableRunTimes() {
        for (int i = 0; i < 3; i++) {                           // three comparable tasks, each running 1 s
            submit(manifest(write("X")));
            var x = claim(a); core.start(x.identity()); advance(SEC); core.report(success(x));
        }
        var job = submit(manifest(write("X")));
        var x = claim(a); core.start(x.identity());
        advance(3 * SEC / 2 - 1);
        assertNull(claim(b), "1.5 x the 1 s median has not passed yet");
        advance(1);
        assertNotNull(claim(b));
        var spec = (Map<?, ?>) taskSnap(job, "X").get("speculation");
        assertEquals("MEDIAN_RUNTIME", spec.get("basis"));
        assertEquals(3, spec.get("samples"));
        assertEquals(3 * SEC / 2, spec.get("threshold_ns"));
    }

    @Test void readyWorkIsServedFifoBeforeAnyBackup() {
        submit(manifest(write("X")));
        var x = claim(a); core.start(x.identity());
        advance(FALLBACK);
        var other = submit(manifest(write("Z")));
        var next = claim(b);
        assertEquals("Z", next.identity().task_id(), "a ready task is never delayed by a backup");
        assertEquals(other, next.identity().job_id());
        var backup = claim(c);
        assertEquals("X", backup.identity().task_id());
        assertEquals(2, backup.identity().attempt_no());
    }

    @Test void atMostOneLiveBackupPerTaskAndNeverOnTheOriginalsWorker() {
        var job = chain();
        var copies = race();
        assertNull(claim(c), "no third copy while two are live");
        assertEquals(copies[0].identity(), claim(a).identity(), "the original's worker gets its own attempt back, never a backup of it");
        assertEquals(2, ((List<?>) taskSnap(job, "X").get("owners")).size());
    }

    @Test void liveBackupsAreCappedAcrossTasks() {
        core = make(1, 0);
        submit(manifest(write("X"))); submit(manifest(write("W")));
        var x = claim(a); core.start(x.identity());
        var w = claim(UUID.randomUUID()); core.start(w.identity());
        advance(FALLBACK);
        assertNotNull(claim(b));
        assertNull(claim(c), "the cap of one live backup holds");
        assertEquals(1L, ((Number) core.metrics().get("live_backups")).longValue());
    }

    // ---- either copy wins ----

    @Test void originalWinsAndTheBackupIsStoppedAndRejected() {
        var job = chain();
        var copies = race(); var original = copies[0]; var backup = copies[1];
        var ack = core.report(success(original));
        assertEquals("ACCEPTED", ack.disposition());
        assertEquals(List.of("SUCCEEDED", "CANCELLED"), attemptStates(job, "X"));
        assertEquals(1, taskSnap(job, "X").get("winner_attempt_no"));
        // Stop: explicit, repeated on every contact; the loser cannot report.
        assertEquals("STOP", core.heartbeat(backup.identity()).disposition());
        assertEquals("STOP", core.heartbeat(backup.identity()).disposition());
        assertEquals(1, events("attempt_stop_sent").size(), "the first delivery is recorded once");
        assertEquals(2L, ((Number) attempts(job, "X").get(1).get("stop_deliveries")).longValue());
        assertEquals("ATTEMPT_CANCELLED", code(() -> core.report(success(backup))));
        assertEquals("ATTEMPT_CANCELLED", code(() -> core.start(backup.identity())));
        var confirmation = new StopConfirmation(backup.identity(), true, 0, 1234);
        var confirmed = core.stopped(confirmation);
        assertEquals("CONFIRMED", confirmed.disposition());
        assertEquals(confirmed, core.stopped(confirmation), "a repeated confirmation gets the same receipt");
        assertEquals("CONFLICT", code(() -> core.stopped(new StopConfirmation(original.identity(), true, 0, 1))), "only a cancelled copy confirms a stop");
        // One accepted success, one release, and the child reads the winner's exact output.
        assertEquals(1, events("task_succeeded").size());
        assertEquals(1, events("dependency_satisfied").size());
        var y = claim(c);
        assertEquals("Y", y.identity().task_id());
        assertEquals(output(original), y.inputs().get("value"));
        core.start(y.identity()); core.report(success(y));
        assertEquals(JobState.SUCCEEDED, core.snapshot(job).get("state"));
        assertEquals(1, events("job_completed").size());
        assertEquals(1L, counter("original_wins"));
    }

    @Test void backupWinsAndTheOriginalsLateReportIsRejectedBeforeAnyStopArrives() {
        var job = chain();
        var copies = race(); var original = copies[0]; var backup = copies[1];
        core.report(success(backup));
        assertEquals(List.of("CANCELLED", "SUCCEEDED"), attemptStates(job, "X"));
        // The original never heard the stop (no heartbeat yet): its report is still refused.
        assertEquals("ATTEMPT_CANCELLED", code(() -> core.report(success(original))));
        assertEquals("STOP", core.heartbeat(original.identity()).disposition());
        var y = claim(c);
        assertEquals(output(backup), y.inputs().get("value"), "the child is bound to the backup's bytes");
        assertNotEquals(output(original), y.inputs().get("value"));
        assertEquals(1L, counter("backup_wins"));
        var cancelled = events("attempt_cancelled").getFirst();
        assertEquals(1, cancelled.get("attempt_no"));
        assertEquals(2, cancelled.get("winner_attempt_no"));
    }

    @Test void racingReportsAcceptOneWinnerAndTheWinnerReplayKeepsItsReceipt() {
        var job = chain();
        var copies = race();
        var first = success(copies[1]); var second = success(copies[0]);
        assertNull(core.prepareReport(first));                 // both pass the unlocked artifact checks
        assertNull(core.prepareReport(second));
        var receipt = core.report(first);
        assertEquals("ATTEMPT_CANCELLED", code(() -> core.report(second)));
        assertEquals(receipt, core.report(first), "an exact replay of the winner gets its saved receipt");
        assertEquals(receipt, core.prepareReport(first));
        assertEquals(1, events("task_succeeded").size());
        assertEquals(1, events("dependency_satisfied").size());
        assertEquals(2, taskSnap(job, "X").get("winner_attempt_no"));
    }

    @Test void aLoserCannotReportItsPeersObjects() {
        chain();
        var copies = race();
        var stolen = new Report(copies[1].identity(), "SUCCESS", Map.of("value", output(copies[0])), null);
        assertEquals("INVALID_INPUT", code(() -> core.report(stolen)), "outputs must live under the reporting attempt's own prefix");
    }

    // ---- lease and failure ----

    @Test void originalExpiresAloneTheBackupKeepsTheTaskWithoutRequeue() {
        var job = chain();
        var copies = race();
        for (int i = 0; i < 4; i++) { advance(LEASE / 4); core.heartbeat(copies[1].identity()); }   // only the backup renews
        assertEquals(List.of("EXPIRED", "RUNNING"), attemptStates(job, "X"));
        assertEquals(TaskState.RUNNING, taskSnap(job, "X").get("state"));
        assertEquals(1, events("task_ready").size(), "no premature requeue while a copy survives");
        assertEquals(2, events("lease_expired").getFirst().get("peer_attempt_no"));
        assertEquals("LEASE_EXPIRED", code(() -> core.report(success(copies[0]))));
        core.report(success(copies[1]));
        assertEquals(TaskState.SUCCEEDED, taskSnap(job, "X").get("state"));
    }

    @Test void aHeartbeatAfterBothDeadlinesRevivesNeitherCopy() {
        var job = chain();
        var copies = race();
        advance(LEASE);                                        // both copies silent for a whole lease
        assertEquals("LEASE_EXPIRED", code(() -> core.heartbeat(copies[0].identity())), "expiry runs before renewal");
        assertEquals(List.of("EXPIRED", "EXPIRED"), attemptStates(job, "X"));
        var retry = claim(c);
        assertEquals(3, retry.identity().attempt_no());
        assertEquals(1, events("task_retried").size());
    }

    @Test void backupLossLeavesTheRenewingOriginalRunningAndAllowsANewBackup() {
        var job = chain();
        var copies = race();
        for (int i = 0; i < 6; i++) { advance(LEASE / 5); core.heartbeat(copies[0].identity()); }
        assertEquals(List.of("RUNNING", "EXPIRED"), attemptStates(job, "X"));
        assertEquals(1, events("task_ready").size());
        var second = claim(c);
        assertNotNull(second, "the still-slow original may get a new backup");
        assertEquals(3, second.identity().attempt_no());
        assertEquals(AttemptRole.BACKUP.name(), attempts(job, "X").get(2).get("role").toString());
    }

    @Test void bothCopiesExpireTheTaskIsRequeuedOnce() {
        var job = chain();
        race();
        advance(LEASE);
        assertEquals(2, core.expireLeases());
        assertEquals(List.of("EXPIRED", "EXPIRED"), attemptStates(job, "X"));
        assertEquals(2, events("task_ready").size(), "one requeue, after the last copy is gone");
        assertEquals(TaskState.READY, taskSnap(job, "X").get("state"));
    }

    @Test void retryableFailureOfOneCopyLeavesThePeerThenTheLastCopyRequeues() {
        var job = chain();
        var copies = race();
        core.report(failure(copies[1], true));
        assertEquals(TaskState.RUNNING, taskSnap(job, "X").get("state"));
        assertEquals(1, events("task_ready").size());
        core.report(failure(copies[0], true));
        assertEquals(TaskState.READY, taskSnap(job, "X").get("state"));
        assertEquals(2, taskSnap(job, "X").get("failure_count"));
        assertEquals(3, claim(c).identity().attempt_no());
    }

    @Test void permanentFailureOfOneCopyLetsTheSurvivingPeerWin() {
        var job = chain();
        var copies = race();
        core.report(failure(copies[1], false));
        assertEquals(TaskState.RUNNING, taskSnap(job, "X").get("state"));
        assertEquals(true, taskSnap(job, "X").get("permanent_failure"));
        core.report(success(copies[0]));
        var y = claim(c); core.start(y.identity()); core.report(success(y));
        assertEquals(JobState.SUCCEEDED, core.snapshot(job).get("state"));
    }

    @Test void permanentThenRetryableFailureFailsTheTaskJobAndDescendants() {
        var job = chain();
        var copies = race();
        core.report(failure(copies[0], false));
        core.report(failure(copies[1], true));
        assertFailed(job);
    }

    @Test void retryableThenPermanentFailureFailsTheTaskJobAndDescendants() {
        var job = chain();
        var copies = race();
        core.report(failure(copies[0], true));
        core.report(failure(copies[1], false));
        assertFailed(job);
    }

    @Test void permanentFailureThenPeerExpiryFailsTheTask() {
        var job = chain();
        var copies = race();
        core.report(failure(copies[0], false));
        advance(LEASE);
        core.expireLeases();
        assertFailed(job);
        assertEquals(TaskState.FAILED, events("lease_expired").getFirst().get("new_state"));
    }

    @Test void permanentFailureWithoutABackupFailsAtOnce() {
        var job = chain();
        var x = claim(a); core.start(x.identity());
        core.report(failure(x, false));
        assertFailed(job);
        assertNull(claim(b), "nothing of a failed job is handed out");
    }

    void assertFailed(UUID job) {
        var snap = core.snapshot(job);
        assertEquals(JobState.FAILED, snap.get("state"));
        assertEquals("X", snap.get("failed_task_id"));
        assertEquals(TaskState.FAILED, taskSnap(job, "X").get("state"));
        assertEquals(TaskState.CANCELLED, taskSnap(job, "Y").get("state"));
        assertEquals(1, events("job_failed").size());
        assertEquals("PERMANENT_FAILURE", events("job_failed").getFirst().get("reason"));
        assertEquals(1, events("task_cancelled").size());
        assertEquals(0, events("job_completed").size());
        assertEquals(1L, counter("failed_jobs"));
        assertEquals(1L, ((Map<?, ?>) core.metrics().get("tasks_by_state")).get("CANCELLED"));
    }

    @Test void theOptionalRetryCapFailsATaskAfterRepeatedRetryableFailures() {
        core = make(2, 2);
        var job = chain();
        var first = claim(a); core.report(failure(first, true));
        var second = claim(a); core.report(failure(second, true));
        assertEquals(JobState.FAILED, core.snapshot(job).get("state"));
        assertEquals("RETRY_LIMIT", events("job_failed").getFirst().get("reason"));
        assertEquals(2, taskSnap(job, "X").get("failure_count"));
    }

    @Test void crashRecoveryWithoutABackupStillRequeuesAfterTheLease() {
        core = new SchedulerCore(new MemoryStateStore(), time::get, SchedulerCore.Settings.ms3(LEASE)
            .withSpeculation(1.5, 0, LEASE + SEC, 3, 2));      // threshold beyond the lease: expiry comes first
        var job = chain();
        var x = claim(a); core.start(x.identity());
        advance(LEASE);
        var retry = claim(b);
        assertEquals(2, retry.identity().attempt_no());
        assertEquals(AttemptRole.ORIGINAL.name(), attempts(job, "X").get(1).get("role").toString());
        assertEquals(0, events("speculation_triggered").size());
        assertEquals(1, ((Map<?, ?>) core.metrics().get("lease_recovery_ns")).get("count"));
    }

    // ---- slowness is inferred, not configured ----

    /** Three 1 s runs on session b, then `slow` loses two races after running 2.5 s each: it is suspected slow. */
    UUID slowWorker() {
        for (int i = 0; i < 3; i++) { submit(manifest(write("X"))); var x = claim(b); core.start(x.identity()); advance(SEC); core.report(success(x)); }
        var slow = UUID.randomUUID();
        for (int i = 0; i < 2; i++) {
            submit(manifest(write("S")));
            var s = claim(slow); core.start(s.identity());
            assertEquals(i > 0, ((Map<?, ?>) core.metrics().get("worker_speed")).containsKey(slow.toString()), "one observed run after the first race");
            advance(3 * SEC / 2);                              // threshold 1.5 s
            var rescue = claim(b); core.start(rescue.identity());
            advance(SEC); core.report(success(rescue));         // the slow copy ran 2.5 s, 2.5x typical, and lost
            core.heartbeat(s.identity());                       // STOP; it is free again
        }
        @SuppressWarnings("unchecked") var speed = (Map<String, Map<String, Object>>) core.metrics().get("worker_speed");
        assertEquals(true, speed.get(slow.toString()).get("suspected_slow"));
        return slow;
    }

    @Test void oneSlowRunIsNotEnoughToSuspectAWorker() {
        for (int i = 0; i < 3; i++) { submit(manifest(write("X"))); var x = claim(b); core.start(x.identity()); advance(SEC); core.report(success(x)); }
        var unlucky = UUID.randomUUID();
        submit(manifest(write("S")));
        var s = claim(unlucky); core.start(s.identity()); advance(3 * SEC); core.report(success(s));
        @SuppressWarnings("unchecked") var speed = (Map<String, Map<String, Object>>) core.metrics().get("worker_speed");
        assertEquals(false, speed.get(unlucky.toString()).get("suspected_slow"));
    }

    @Test void aSuspectedSlowWorkerIsNotGivenBackups() {
        var slow = slowWorker();
        submit(manifest(write("T")));
        var t = claim(c); core.start(t.identity());
        advance(2 * SEC);
        assertNull(claim(slow), "a suspected-slow worker is not given a backup");
        var backup = claim(b);
        assertEquals("T", backup.identity().task_id());
        assertEquals(2, backup.identity().attempt_no(), "a healthy idle worker gets the backup instead");
    }

    @Test void aSuspectedSlowWorkerTakesReadyWorkOnlyAfterTheGracePeriod() {
        var slow = slowWorker();
        var job = submit(manifest(write("Z")));
        assertNull(claim(slow), "a fresh ready task is left for a healthy worker");
        advance(TimeUnit.MILLISECONDS.toNanos(300));
        var z = claim(slow);
        assertNotNull(z, "after the grace period the slow worker still helps");
        assertEquals(job, z.identity().job_id());
        assertTrue(counter("slow_worker_deferrals") >= 1);
        submit(manifest(write("W")));
        assertEquals("W", claim(c).identity().task_id(), "a healthy worker is never deferred");
    }

    @Test void speculationOffKeepsMs3Behaviour() {
        var ms3 = new SchedulerCore(new MemoryStateStore(), time::get, LEASE);
        var m = manifest(write("X"));
        ms3.submit(new Submission(ms3.runId(), m));
        var x = ms3.claim(new Claim(ms3.runId(), a, UUID.randomUUID())); ms3.start(x.identity());
        for (int i = 0; i < 10; i++) { advance(LEASE - 1); ms3.heartbeat(x.identity()); }
        assertNull(ms3.claim(new Claim(ms3.runId(), b, UUID.randomUUID())));
    }

    // ---- space recovery (Team 1 §§4.3.5, 4.7.1) ----

    @Test void reclaimIsOffByDefaultSoMs3OrphansAreKept() {
        chain();
        var copies = race();
        core.report(success(copies[1]));
        assertEquals(List.of(), core.drainGarbage(100));
    }

    @Test void onlyCopiesThatCanNeverBeAcceptedAreQueuedForDeletion() {
        core = new SchedulerCore(new MemoryStateStore(), time::get, SchedulerCore.Settings.ms3(LEASE).withReclaim(true)
            .withSpeculation(1.5, TimeUnit.MILLISECONDS.toNanos(100), FALLBACK, 3, 2));
        chain();
        var copies = race();
        core.report(success(copies[1]));                       // the backup wins; the original is cancelled
        assertEquals(List.of(copies[0].output_prefix() + "value"), core.drainGarbage(100), "the loser's keys, never the winner's");
        assertEquals(List.of(), core.drainGarbage(100));
        core.stopped(new StopConfirmation(copies[0].identity(), true, 0, 1));
        assertEquals(List.of(copies[0].output_prefix() + "value"), core.drainGarbage(100), "queued again once it stopped, for late uploads");
        var y = claim(c); core.start(y.identity());
        advance(LEASE); core.expireLeases();                    // an expired copy can never be accepted either
        assertEquals(List.of(y.output_prefix() + "value"), core.drainGarbage(100));
        core.garbageResult(2, 1, List.of("retry-me"));
        assertEquals(List.of("retry-me"), core.drainGarbage(100), "a transient delete failure is retried");
        assertEquals(2L, counter("garbage_deleted"));
        assertEquals(1L, counter("garbage_absent"));
        assertEquals(1L, counter("garbage_delete_failures"));
    }

    // ---- metrics are bounded (Team 1 §4.5.5) ----

    @Test void metricsCopyBoundedWindowsAndExactGauges() {
        for (int i = 0; i < 300; i++) {
            submit(manifest(write("X")));
            var x = claim(a); core.start(x.identity()); core.report(success(x));
        }
        var metrics = core.metrics();
        assertEquals(300, ((Map<?, ?>) metrics.get("job_duration_ns")).get("count"));
        assertEquals(300L, ((Map<?, ?>) metrics.get("tasks_by_state")).get("SUCCEEDED"));
        assertEquals(0L, ((Map<?, ?>) metrics.get("tasks_by_state")).get("READY"));
        assertTrue((int) metrics.get("metric_window") >= 300);
    }
}
