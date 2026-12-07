package edu.vt.dag;

import java.util.*;
import static edu.vt.dag.Model.*;

/** Mutable records are reachable only during a StateStore command. */
public final class SchedulerState {
    /** Metric windows keep at most this many recent samples, so a metrics read is bounded however long the run. */
    static final int METRIC_WINDOW=10_000;
    final UUID runId=UUID.randomUUID();
    final Map<UUID,Job> jobs=new LinkedHashMap<>();
    /** FIFO of READY tasks. Only ORIGINAL attempts come from here; backups never take a ready task's place. */
    final ArrayDeque<TaskRef> ready=new ArrayDeque<>();
    /** Ownership: worker session -> the one live attempt it holds (ORIGINAL or BACKUP). Removed when the attempt ends. */
    final Map<UUID,Identity> active=new HashMap<>();
    final Map<UUID,ClaimReceipt> claims=new HashMap<>();
    /** Each session's latest empty claim, so a replayed idle poll stays empty without one record per poll. */
    final Map<UUID,Claim> idleClaims=new HashMap<>();
    /** Bounded polling evidence per session: {empty claims, elapsed_ns of the latest}. */
    final Map<UUID,long[]> polling=new TreeMap<>();
    final List<Map<String,Object>> events=new ArrayList<>();
    final Map<String,Long> counters=new TreeMap<>();
    /** MS5: tasks whose live attempt crossed its speculation threshold, in trigger order, waiting for an idle worker. */
    final LinkedHashSet<TaskRef> backupWanted=new LinkedHashSet<>();
    /** MS5: run times (start to accepted success) of recent winning attempts, per comparable-task key. */
    final Map<String,ArrayDeque<Long>> runTimes=new HashMap<>();
    /** Incrementally maintained gauges and bounded sample windows (Team 1 §4.5.5: no full-history scan under the lock). */
    final Map<TaskState,Long> taskStates=new EnumMap<>(TaskState.class);
    final ArrayDeque<Long> jobDurations=new ArrayDeque<>(),schedulingLatency=new ArrayDeque<>(),leaseRecovery=new ArrayDeque<>();
    /** MS5: output keys of copies that can never be accepted (cancelled, expired, failed), waiting for deletion from the store. */
    final ArrayDeque<String> garbage=new ArrayDeque<>();
    /** MS5: per worker session {EWMA of run time / typical run time, samples}; one entry per session, used to infer slow workers. */
    final Map<UUID,double[]> sessionSpeed=new TreeMap<>();
    long readySequence;
    record TaskRef(UUID jobId,String taskId) {}
    record ClaimReceipt(Claim request,Identity identity) {}
    static void sample(ArrayDeque<Long> window,long value) {window.addLast(value);if(window.size()>METRIC_WINDOW)window.removeFirst();}
    static final class Job {
        final Manifest manifest;
        final Map<String,Task> tasks=new TreeMap<>();
        final long acceptedNs;
        JobState state=JobState.ACCEPTED;
        Long completedNs,failedNs;
        String failedTaskId;
        Job(Manifest m,long ns) {manifest=m;acceptedNs=ns;m.tasks().forEach(t->tasks.put(t.task_id(),new Task(t)));}
    }
    /** The scheduler's record of one speculation decision: why and when a backup was wanted. */
    record Speculation(int attemptNo,long thresholdNs,String basis,int samples,long runningNs,long triggeredNs) {}
    static final class Task {
        final TaskSpec spec;
        final Set<String> satisfied=new TreeSet<>();
        final List<String> children=new ArrayList<>();
        final List<Attempt> attempts=new ArrayList<>();
        TaskState state=TaskState.BLOCKED;
        long readyNs,readySeq;
        Map<String,Artifact> acceptedOutputs;
        /** MS5: attempt number of the accepted success; null until one is accepted. */
        Integer winner;
        /** MS5: explicit failures so far, and whether any of them was permanent. */
        int failures;
        boolean permanentFailure;
        /** MS5: the latest speculation decision, kept for the snapshot. */
        Speculation speculation;
        /** Last sign of life of an expired copy whose task was requeued; consumed by the next assignment (recovery metric). */
        Long recoveryFromNs;
        Task(TaskSpec spec) {this.spec=spec;}
        Attempt latest() {return attempts.isEmpty()?null:attempts.getLast();}
        /** Attempts that still hold a lease: at most two, an ORIGINAL and one BACKUP. */
        List<Attempt> live() {return attempts.stream().filter(Attempt::live).toList();}
    }
    static final class Attempt {
        final Identity identity;
        final long readyNs,assignedNs;
        final Map<String,Artifact> inputs;
        final AttemptRole role;
        /** For a BACKUP: the attempt number of the live copy it races. */
        final Integer backupOf;
        long assignmentSeq;
        Long startedNs,finishedNs;
        /** Lease (MS3): owned while now < leaseDeadlineNs; renewed by start and heartbeats. */
        long leaseDeadlineNs,lastAliveNs,renewals;
        AttemptState state=AttemptState.ASSIGNED;
        Ack startAck,reportAck;
        Report receipt;
        /** MS5: set when this attempt lost the race; the stop instruction is repeated on every contact. */
        Integer cancelledBy;
        Long stopFirstSentNs;
        long stopDeliveries;
        StopConfirmation stopConfirmation;
        Ack stopConfirmAck;
        /** True once speculation has fired for this attempt, so it triggers at most once. */
        boolean speculated;
        Attempt(Identity id,long readyNs,long assignedNs,Map<String,Artifact> inputs,AttemptRole role,Integer backupOf) {
            identity=id;this.readyNs=readyNs;this.assignedNs=assignedNs;this.inputs=Map.copyOf(inputs);this.role=role;this.backupOf=backupOf;
        }
        boolean live() {return state==AttemptState.ASSIGNED||state==AttemptState.RUNNING;}
    }
}
