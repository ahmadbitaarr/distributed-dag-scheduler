package edu.vt.dag;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import static edu.vt.dag.Model.*;
import static edu.vt.dag.SchedulerState.*;

/**
 * Transport-independent state machine. Every public method is one atomic command on the StateStore,
 * which serializes them; no command performs I/O.
 *
 * <p><b>Ownership.</b> An attempt is owned through a lease on the injected monotonic clock:
 * assignment grants it, start and heartbeats renew it, and an attempt whose deadline passes is
 * EXPIRED. Expiry is applied at the start of every mutating command and by the periodic scan, so
 * no decision ever sees a stale lease. The ownership tuple is (run, job, task, attempt_no, worker
 * session); the attempt number is the fencing token and also names the attempt's output prefix.
 *
 * <p><b>Speculation (MS5).</b> A task normally has one live attempt. When its RUNNING attempt has
 * run longer than a threshold derived from comparable tasks, the task is marked as wanting a
 * backup, and the next idle worker on a different session (and not suspected slow) gets a second,
 * concurrent attempt with its own lease, attempt number and output prefix. Backups are handed out
 * only when the FIFO ready queue is empty and their number is capped, so they never delay ready
 * work. At most two copies of a task are ever live.
 *
 * <p><b>Winner.</b> The first SUCCESS report the scheduler accepts wins, atomically, inside one
 * command: the winner's outputs become the task's accepted outputs, every other live copy becomes
 * CANCELLED (its later start/report gets 409 ATTEMPT_CANCELLED and its heartbeats get a STOP
 * disposition, repeated on every contact), and children are released exactly once, bound to the
 * winner's exact output keys. An uploaded object alone never wins: only an accepted report does.
 *
 * <p><b>Failure.</b> A copy that fails or expires while its peer is live leaves the peer running.
 * When no copy is left, a retryable failure or an expiry requeues the task at the FIFO tail; a
 * permanent failure (or the optional retry cap) fails the task and the job and cancels the
 * task's blocked descendants.
 */
public final class SchedulerCore {
    public static final long DEFAULT_LEASE_NS=5_000_000_000L;
    /**
     * Every tunable in one place. {@link #ms3(long)} keeps MS3 behaviour: no speculation, no retry cap.
     * slowGraceNs: with speculation on, a session inferred to be slow takes a READY task only once that
     * task has waited this long, so healthy workers get ready work first (0 disables the deferral).
     */
    public record Settings(long leaseNs,boolean speculation,double multiplier,long minThresholdNs,long fallbackNs,
                           int minSamples,int maxLiveBackups,int maxTaskFailures,long slowGraceNs,boolean reclaim) {
        public Settings {
            if(leaseNs<=0)throw new IllegalArgumentException("Lease must be positive");
            if(!(multiplier>=1.0) || minThresholdNs<0 || fallbackNs<0 || minSamples<1 || maxLiveBackups<0 || maxTaskFailures<0 || slowGraceNs<0)
                throw new IllegalArgumentException("Invalid speculation or retry settings");
        }
        public static Settings ms3(long leaseNs) {return new Settings(leaseNs,false,1.5,TimeUnit.MILLISECONDS.toNanos(200),TimeUnit.SECONDS.toNanos(2),3,2,0,TimeUnit.MILLISECONDS.toNanos(300),false);}
        public Settings withSpeculation(double multiplier,long minThresholdNs,long fallbackNs,int minSamples,int maxLiveBackups) {
            return new Settings(leaseNs,true,multiplier,minThresholdNs,fallbackNs,minSamples,maxLiveBackups,maxTaskFailures,slowGraceNs,reclaim);
        }
        public Settings withMaxTaskFailures(int max) {return new Settings(leaseNs,speculation,multiplier,minThresholdNs,fallbackNs,minSamples,maxLiveBackups,max,slowGraceNs,reclaim);}
        public Settings withSlowGrace(long ns) {return new Settings(leaseNs,speculation,multiplier,minThresholdNs,fallbackNs,minSamples,maxLiveBackups,maxTaskFailures,ns,reclaim);}
        /** Delete objects of copies that can never be accepted (off in MS3, where such orphans are kept). */
        public Settings withReclaim(boolean on) {return new Settings(leaseNs,speculation,multiplier,minThresholdNs,fallbackNs,minSamples,maxLiveBackups,maxTaskFailures,slowGraceNs,on);}
        Map<String,Object> describe() {
            return map("speculation_enabled",speculation,"speculation_multiplier",multiplier,"speculation_min_threshold_ns",minThresholdNs,
                "speculation_fallback_ns",fallbackNs,"speculation_min_samples",minSamples,"speculation_max_live_backups",maxLiveBackups,"max_task_failures",maxTaskFailures,
                "slow_worker_grace_ns",slowGraceNs,"slow_worker_min_samples",SLOW_MIN_SAMPLES,"reclaim_objects",reclaim);
        }
    }
    /** Observed runs needed before a session can be suspected slow, so one unlucky run never sidelines a healthy worker. */
    static final int SLOW_MIN_SAMPLES=2;
    /** Recent winning run times kept per comparable-task key. */
    static final int RUNTIME_WINDOW=64;
    private static final List<String> COUNTERS=List.of("accepted_jobs","accepted_logical_successes","explicit_failed_attempts","expired_attempts",
        "lease_renewals","retries_assigned","duplicate_reports","rejected_reports","empty_claims","speculations_triggered","backups_assigned",
        "backup_wins","original_wins","attempts_cancelled","stop_deliveries","stop_confirmations","permanent_failures","failed_tasks","failed_jobs","cancelled_tasks",
        "garbage_keys_enqueued","garbage_deleted","garbage_absent","garbage_delete_failures","slow_worker_deferrals");
    private final StateStore store;
    private final LongSupplier clock;
    private final long origin;
    private final Settings settings;
    public SchedulerCore(StateStore store,LongSupplier clock,Settings settings) {
        this.store=store;this.clock=clock;this.settings=settings;origin=clock.getAsLong();
    }
    public SchedulerCore(StateStore store,LongSupplier clock,long leaseNs) {this(store,clock,Settings.ms3(leaseNs));}
    public SchedulerCore(StateStore store,LongSupplier clock) {this(store,clock,DEFAULT_LEASE_NS);}
    public SchedulerCore() {this(new MemoryStateStore(),System::nanoTime);}
    long now() {return clock.getAsLong()-origin;}
    public long leaseNs() {return settings.leaseNs();}
    public Settings settings() {return settings;}
    public UUID runId() {return store.command(s->s.runId);}
    public static Map<String,Object> map(Object... pairs) {
        var m=new LinkedHashMap<String,Object>();
        for(int i=0;i<pairs.length;i+=2) m.put((String)pairs[i],pairs[i+1]);
        return Collections.unmodifiableMap(m);
    }
    private void run(SchedulerState s,UUID run) {ApiException.require(run!=null,"scheduler_run_id required");if(!s.runId.equals(run)) throw new ApiException(409,"STALE_RUN","Scheduler run changed");}
    private void count(SchedulerState s,String key) {s.counters.merge(key,1L,Long::sum);}
    private long event(SchedulerState s,String type,String request,Identity id,UUID job,String task,Object... detail) {
        long seq=s.events.size()+1L;
        var fields=new LinkedHashMap<>(map("schema_version",1,"scheduler_run_id",s.runId,"event_type",type,
            "producer","scheduler","producer_seq",seq,"scheduler_event_seq",seq,"utc_timestamp",Instant.now().toString(),
            "elapsed_ns",now(),"request_id",request,"job_id",id==null?job:id.job_id(),"task_id",id==null?task:id.task_id(),
            "attempt_no",id==null?null:id.attempt_no(),"worker_session_id",id==null?null:id.worker_session_id()));
        fields.putAll(map(detail)); s.events.add(Collections.unmodifiableMap(fields)); return seq;
    }
    /** All task-state changes go through here so the per-state gauges stay exact without scanning. */
    private void state(SchedulerState s,Task t,TaskState next) {
        s.taskStates.merge(t.state,-1L,Long::sum);t.state=next;s.taskStates.merge(next,1L,Long::sum);
    }
    /** The task state implied by its live copies: RUNNING if any copy started, else ASSIGNED. */
    private static TaskState liveState(Task t) {return t.live().stream().anyMatch(a->a.state==AttemptState.RUNNING)?TaskState.RUNNING:TaskState.ASSIGNED;}
    private void ready(SchedulerState s,UUID job,Task t,String request,TaskState old) {
        state(s,t,TaskState.READY);t.readyNs=now();t.readySeq=++s.readySequence;
        s.ready.add(new TaskRef(job,t.spec.task_id()));
        event(s,"task_ready",request,null,job,t.spec.task_id(),"old_state",old,"new_state",t.state,"ready_seq",t.readySeq,"satisfied_parents",List.copyOf(t.satisfied));
    }
    /** End an attempt's ownership: its session may claim again. */
    private static void release(SchedulerState s,Attempt a) {s.active.remove(a.identity.worker_session_id(),a.identity);}
    /**
     * Space recovery: a copy that can never be accepted (cancelled, expired or failed) may have uploaded
     * objects under its own attempt prefix; queue those keys for deletion. Accepted outputs and source
     * inputs are never queued, and no child is ever bound to a non-accepted copy's objects.
     */
    private void discard(SchedulerState s,Task t,Attempt a) {
        if(!settings.reclaim())return;   // off: orphaned objects are kept, as in MS3
        for(String name:t.spec.outputs()){s.garbage.addLast(Model.prefix(a.identity)+name);count(s,"garbage_keys_enqueued");}
    }
    /** Up to max keys to delete from the artifact store (the caller deletes them outside the scheduler lock). */
    public List<String> drainGarbage(int max) {
        return store.command(s->{var keys=new ArrayList<String>();while(keys.size()<max && !s.garbage.isEmpty())keys.add(s.garbage.removeFirst());return keys;});
    }
    /** Results of one deletion pass; keys that failed for a transient reason are queued again. */
    public void garbageResult(long deleted,long absent,List<String> retry) {
        store.command(s->{s.counters.merge("garbage_deleted",deleted,Long::sum);s.counters.merge("garbage_absent",absent,Long::sum);
            s.counters.merge("garbage_delete_failures",(long)retry.size(),Long::sum);retry.forEach(s.garbage::addLast);return null;});
    }
    /** Expire every lease whose deadline has passed, in assignment order. */
    private int expire(SchedulerState s) {
        long now=now();var due=new ArrayList<Attempt>();
        for(var id:s.active.values()){var a=attemptOf(s,id);if(a.leaseDeadlineNs<=now)due.add(a);}
        due.sort(Comparator.comparingLong(a->a.assignmentSeq));
        for(var a:due) {
            var id=a.identity;var j=s.jobs.get(id.job_id());var t=j.tasks.get(id.task_id());TaskState old=t.state;String request="lease:"+id;
            a.state=AttemptState.EXPIRED;a.finishedNs=now;release(s,a);count(s,"expired_attempts");discard(s,t,a);
            var peers=t.live();
            if(!peers.isEmpty()) {
                // A surviving copy keeps the task: no requeue. If the lost copy was the backup, the original may speculate again.
                var peer=peers.getFirst();if(a.role==AttemptRole.BACKUP)peer.speculated=false;
                state(s,t,liveState(t));
                event(s,"lease_expired",request,id,null,null,"old_state",old,"new_state",t.state,"lease_deadline_elapsed_ns",a.leaseDeadlineNs,
                    "last_alive_elapsed_ns",a.lastAliveNs,"lease_renewals",a.renewals,"role",a.role,"peer_attempt_no",peer.identity.attempt_no());
            } else if(t.permanentFailure) {
                event(s,"lease_expired",request,id,null,null,"old_state",old,"new_state",TaskState.FAILED,"lease_deadline_elapsed_ns",a.leaseDeadlineNs,
                    "last_alive_elapsed_ns",a.lastAliveNs,"lease_renewals",a.renewals,"role",a.role,"peer_attempt_no",null);
                fail(s,j,t,request,"PERMANENT_FAILURE");
            } else {
                event(s,"lease_expired",request,id,null,null,"old_state",old,"new_state",TaskState.READY,"lease_deadline_elapsed_ns",a.leaseDeadlineNs,
                    "last_alive_elapsed_ns",a.lastAliveNs,"lease_renewals",a.renewals,"role",a.role,"peer_attempt_no",null);
                s.backupWanted.remove(new TaskRef(id.job_id(),id.task_id()));t.recoveryFromNs=a.lastAliveNs;
                ready(s,id.job_id(),t,request,old);
            }
        }
        return due.size();
    }
    /** Periodic scan entry point (MS3 name kept): expire leases, then look for stragglers. Commands also do both. */
    public int expireLeases() {return store.command(s->{int n=expire(s);speculate(s);return n;});}
    // ---- speculation ----
    private static String comparable(TaskSpec spec) {var p=spec.parameters();return spec.operation()+"|delay="+p.delay_ms()+"|height="+p.height();}
    /** Threshold for one task: multiplier x the median run time of recent accepted copies of comparable tasks, or the fallback. */
    private Speculation threshold(SchedulerState s,Task t,Attempt a,long running) {
        var window=s.runTimes.get(comparable(t.spec));int n=window==null?0:window.size();
        if(n>=settings.minSamples()) {
            long median=median(window);
            return new Speculation(a.identity.attempt_no(),Math.max(settings.minThresholdNs(),(long)Math.ceil(settings.multiplier()*median)),"MEDIAN_RUNTIME",n,running,now());
        }
        return new Speculation(a.identity.attempt_no(),Math.max(settings.minThresholdNs(),settings.fallbackNs()),"FALLBACK",n,running,now());
    }
    private static long median(Collection<Long> values) {var v=new ArrayList<>(values);v.sort(Long::compare);return v.get((v.size()-1)/2);}
    /** Mark tasks whose single live, RUNNING copy has run past its threshold. Bounded by the number of live attempts. */
    private void speculate(SchedulerState s) {
        if(!settings.speculation())return;
        long now=now();
        for(var id:List.copyOf(s.active.values())) {
            var a=attemptOf(s,id);var t=task(s.jobs.get(id.job_id()),id);
            if(a.state!=AttemptState.RUNNING || a.speculated || t.live().size()!=1)continue;
            long running=now-a.startedNs;var decision=threshold(s,t,a,running);
            if(running<decision.thresholdNs())continue;
            a.speculated=true;t.speculation=decision;s.backupWanted.add(new TaskRef(id.job_id(),id.task_id()));count(s,"speculations_triggered");
            event(s,"speculation_triggered","speculate:"+id,id,null,null,"running_ns",running,"threshold_ns",decision.thresholdNs(),"basis",decision.basis(),
                "samples",decision.samples(),"multiplier",settings.multiplier(),"trigger_elapsed_ns",decision.triggeredNs());
        }
    }
    /** Worker sessions whose observed run times are well above typical are not given backups (slowness is inferred, never configured). */
    private boolean suspectedSlow(SchedulerState s,UUID session) {var p=s.sessionSpeed.get(session);return p!=null && p[1]>=SLOW_MIN_SAMPLES && p[0]>=settings.multiplier();}
    /** A suspected-slow session waits for ready work that no healthy worker took within the grace period. */
    private boolean deferSlow(SchedulerState s,UUID session) {
        if(!settings.speculation() || settings.slowGraceNs()==0 || s.ready.isEmpty() || !suspectedSlow(s,session))return false;
        var head=s.ready.peekFirst();var t=s.jobs.get(head.jobId()).tasks.get(head.taskId());
        boolean defer=now()-t.readyNs<settings.slowGraceNs();
        if(defer)count(s,"slow_worker_deferrals");
        return defer;
    }
    private void observeSpeed(SchedulerState s,UUID session,double ratio) {
        var p=s.sessionSpeed.computeIfAbsent(session,k->new double[2]);p[0]=p[1]==0?ratio:0.5*p[0]+0.5*ratio;p[1]++;
    }
    private long liveBackups(SchedulerState s) {return s.active.values().stream().filter(id->attemptOf(s,id).role==AttemptRole.BACKUP).count();}
    /** First task in trigger order that may get a backup on this session; drops entries that no longer need one. */
    private Task backupFor(SchedulerState s,UUID session) {
        if(!settings.speculation() || s.backupWanted.isEmpty() || suspectedSlow(s,session) || liveBackups(s)>=settings.maxLiveBackups())return null;
        for(var it=s.backupWanted.iterator();it.hasNext();) {
            var ref=it.next();var j=s.jobs.get(ref.jobId());var t=j.tasks.get(ref.taskId());var live=t.live();
            if(live.size()!=1 || live.getFirst().state!=AttemptState.RUNNING || j.state==JobState.FAILED){it.remove();continue;}
            if(live.getFirst().identity.worker_session_id().equals(session))continue;   // never back up a copy on its own worker
            it.remove();return t;
        }
        return null;
    }
    // ---- commands ----
    public record SubmissionResult(int status,Map<String,Object> body) {}
    public SubmissionResult submissionReplay(Submission r) {
        return store.command(s->{run(s,r.scheduler_run_id());var j=s.jobs.get(r.manifest().job_id());
            if(j==null)return null;
            if(!j.manifest.equals(r.manifest()))throw ApiException.conflict("Job ID already has a different manifest");
            return new SubmissionResult(200,map("scheduler_run_id",s.runId,"job_id",j.manifest.job_id(),"state",j.state,"scheduler_event_seq",s.events.size()));});
    }
    public SubmissionResult submit(Submission r) {
        return store.command(s->{
            run(s,r.scheduler_run_id());ManifestValidator.validate(r.manifest());
            var existing=s.jobs.get(r.manifest().job_id());
            if(existing!=null) {
                if(!existing.manifest.equals(r.manifest()))throw ApiException.conflict("Job ID already has a different manifest");
                return new SubmissionResult(200,map("scheduler_run_id",s.runId,"job_id",r.manifest().job_id(),"state",existing.state,"scheduler_event_seq",s.events.size()));
            }
            var j=new Job(r.manifest(),now()); UUID job=r.manifest().job_id();String request=job.toString();
            for(var t:j.tasks.values())for(String p:t.spec.parents())j.tasks.get(p).children.add(t.spec.task_id());
            s.jobs.put(job,j);count(s,"accepted_jobs");s.taskStates.merge(TaskState.BLOCKED,(long)j.tasks.size(),Long::sum);
            event(s,"job_submitted",request,null,job,null,"state",j.state);
            for(var t:j.tasks.values())if(t.spec.parents().isEmpty())ready(s,job,t,request,null);
            return new SubmissionResult(201,map("scheduler_run_id",s.runId,"job_id",job,"state",j.state,"scheduler_event_seq",s.events.size()));
        });
    }
    private static Task task(Job j,Identity id) {return j.tasks.get(id.task_id());}
    private static Attempt attemptOf(SchedulerState s,Identity id) {return s.jobs.get(id.job_id()).tasks.get(id.task_id()).attempts.get(id.attempt_no()-1);}
    private Task task(SchedulerState s,Identity id) {
        ManifestValidator.identity(id);run(s,id.scheduler_run_id());
        var j=s.jobs.get(id.job_id());
        if(j==null || !j.tasks.containsKey(id.task_id()))throw ApiException.conflict("Unknown task in this run");
        return j.tasks.get(id.task_id());
    }
    private Attempt attempt(SchedulerState s,Identity id) {
        var t=task(s,id);
        if(id.attempt_no()>t.attempts.size())throw ApiException.conflict("Unknown attempt");
        var a=t.attempts.get(id.attempt_no()-1);
        if(!a.identity.equals(id))throw ApiException.conflict("Attempt owner mismatch");
        return a;
    }
    private static ApiException cancelled() {return new ApiException(409,"ATTEMPT_CANCELLED","A concurrent attempt's success was accepted; stop this attempt");}
    /** The caller must be a live copy that still owns its lease. Expired and cancelled copies get distinct codes. */
    private void live(SchedulerState s,Task t,Attempt a) {
        if(a.state==AttemptState.EXPIRED)throw new ApiException(409,"LEASE_EXPIRED","Attempt lease expired; its task was requeued");
        if(a.state==AttemptState.CANCELLED)throw cancelled();
        if(!a.live() || !a.identity.equals(s.active.get(a.identity.worker_session_id())) ||
          !(t.state==TaskState.ASSIGNED||t.state==TaskState.RUNNING)) throw ApiException.conflict("Stale or terminal attempt");
    }
    private Assignment assignment(SchedulerState s,Identity id) {
        var t=task(s,id);var a=attempt(s,id);
        return new Assignment(s.runId,id,t.spec,a.inputs,Model.prefix(id),a.assignmentSeq,a.live()?"EXECUTE":"TERMINAL_"+a.state);
    }
    /** Inputs are bound at assignment to the parents' accepted (winning) outputs, never to a losing copy's objects. */
    private static Map<String,Artifact> inputs(Job j,Task t) {
        var inputs=new TreeMap<String,Artifact>();
        for(var e:t.spec.inputs().entrySet()) {var b=e.getValue();inputs.put(e.getKey(),b.source()!=null?b.source():j.tasks.get(b.task_id()).acceptedOutputs.get(b.output_name()));}
        return inputs;
    }
    public Assignment claim(Claim r) {
        return store.command(s->{
            ManifestValidator.claim(r);run(s,r.scheduler_run_id());expire(s);
            var receipt=s.claims.get(r.claim_id());
            if(receipt!=null) {
                if(!receipt.request().equals(r))throw ApiException.conflict("Claim ID reused with different identity");
                return receipt.identity()==null?null:assignment(s,receipt.identity());
            }
            if(r.equals(s.idleClaims.get(r.worker_session_id())))return null;   // replay of this session's latest empty poll
            String req=r.claim_id().toString();
            Identity id=s.active.get(r.worker_session_id());
            Task backup=null;
            // Ready work for this session: FIFO, except that a suspected-slow session waits out the grace period.
            boolean readyWork=id==null && !s.ready.isEmpty() && !deferSlow(s,r.worker_session_id());
            if(id==null && !readyWork) {speculate(s);backup=backupFor(s,r.worker_session_id());}
            if(id==null && !readyWork && backup==null) {
                // An idle poll records no history and replaces the session's previous idle receipt, so an
                // idle system's memory stays flat no matter how long workers poll.
                s.idleClaims.put(r.worker_session_id(),r);count(s,"empty_claims");
                var p=s.polling.computeIfAbsent(r.worker_session_id(),k->new long[2]);p[0]++;p[1]=now();
                return null;
            }
            event(s,"work_claim",req,null,null,null,"worker_session_id",r.worker_session_id());
            if(id==null && backup!=null) {
                // A speculative copy: same inputs as the copy it races, its own lease, attempt number and output prefix.
                var original=backup.live().getFirst();var j=s.jobs.get(original.identity.job_id());TaskState old=backup.state;
                id=new Identity(s.runId,original.identity.job_id(),backup.spec.task_id(),backup.attempts.size()+1,r.worker_session_id());
                var a=new Attempt(id,backup.speculation.triggeredNs(),now(),original.inputs,AttemptRole.BACKUP,original.identity.attempt_no());
                backup.attempts.add(a);a.lastAliveNs=a.assignedNs;a.leaseDeadlineNs=a.assignedNs+settings.leaseNs();
                s.active.put(r.worker_session_id(),id);count(s,"backups_assigned");sample(s.schedulingLatency,a.assignedNs-a.readyNs);
                a.assignmentSeq=event(s,"task_assigned",req,id,null,null,"old_state",old,"new_state",backup.state,"ready_seq",backup.readySeq,"ready_elapsed_ns",a.readyNs,
                    "assigned_elapsed_ns",a.assignedNs,"lease_deadline_elapsed_ns",a.leaseDeadlineNs,"role",AttemptRole.BACKUP,"backup_of_attempt_no",a.backupOf,
                    "backup_of_worker_session_id",original.identity.worker_session_id(),"threshold_ns",backup.speculation.thresholdNs(),"inputs",a.inputs);
                if(j.state==JobState.ACCEPTED)j.state=JobState.RUNNING;
            } else if(id==null) {
                var ref=s.ready.remove(); var j=s.jobs.get(ref.jobId());var t=j.tasks.get(ref.taskId());
                if(t.state!=TaskState.READY)throw new IllegalStateException("Non-ready FIFO entry");
                id=new Identity(s.runId,ref.jobId(),ref.taskId(),t.attempts.size()+1,r.worker_session_id());
                var a=new Attempt(id,t.readyNs,now(),inputs(j,t),AttemptRole.ORIGINAL,null);t.attempts.add(a);state(s,t,TaskState.ASSIGNED);
                a.lastAliveNs=a.assignedNs;a.leaseDeadlineNs=a.assignedNs+settings.leaseNs();
                s.active.put(r.worker_session_id(),id);if(j.state==JobState.ACCEPTED)j.state=JobState.RUNNING;
                sample(s.schedulingLatency,a.assignedNs-a.readyNs);
                if(t.recoveryFromNs!=null){sample(s.leaseRecovery,a.assignedNs-t.recoveryFromNs);t.recoveryFromNs=null;}
                a.assignmentSeq=event(s,"task_assigned",req,id,null,null,"old_state",TaskState.READY,"new_state",t.state,"ready_seq",t.readySeq,"ready_elapsed_ns",a.readyNs,
                    "assigned_elapsed_ns",a.assignedNs,"lease_deadline_elapsed_ns",a.leaseDeadlineNs,"role",AttemptRole.ORIGINAL,"backup_of_attempt_no",null,
                    "backup_of_worker_session_id",null,"threshold_ns",null,"inputs",a.inputs);
                if(id.attempt_no()>1) {
                    var previous=t.attempts.get(id.attempt_no()-2);count(s,"retries_assigned");
                    event(s,"task_retried",req,id,null,null,"previous_attempt_no",id.attempt_no()-1,"previous_attempt_state",previous.state,
                        "previous_last_alive_elapsed_ns",previous.lastAliveNs,"previous_finished_elapsed_ns",previous.finishedNs);
                }
            }
            s.claims.put(r.claim_id(),new ClaimReceipt(r,id));
            return assignment(s,id);
        });
    }
    public Ack start(Identity id) {
        return store.command(s->{
            var t=task(s,id);expire(s);var a=attempt(s,id);
            // An expired or cancelled attempt is dead to every message, including a replayed start whose ack was lost.
            if(a.state==AttemptState.EXPIRED)throw new ApiException(409,"LEASE_EXPIRED","Attempt lease expired; its task was requeued");
            if(a.state==AttemptState.CANCELLED)throw cancelled();
            if(a.startAck!=null)return a.startAck;
            live(s,t,a);if(a.state!=AttemptState.ASSIGNED)throw ApiException.conflict("Start requires ASSIGNED");
            TaskState old=t.state;a.state=AttemptState.RUNNING;a.startedNs=now();renew(a);state(s,t,TaskState.RUNNING);
            long seq=event(s,"task_started","start:"+id,id,null,null,"old_state",old,"new_state",t.state,"role",a.role);
            return a.startAck=new Ack(s.runId,seq,"ACCEPTED");
        });
    }
    private void renew(Attempt a) {a.lastAliveNs=now();a.leaseDeadlineNs=a.lastAliveNs+settings.leaseNs();}
    /**
     * Renew the caller's lease. 409 LEASE_EXPIRED (or CONFLICT) tells the worker to abandon the attempt.
     * A cancelled (losing) copy instead gets disposition STOP, on this and every later heartbeat.
     */
    public Ack heartbeat(Identity id) {
        return store.command(s->{
            var t=task(s,id);expire(s);var a=attempt(s,id);
            if(a.state==AttemptState.CANCELLED) {
                a.stopDeliveries++;count(s,"stop_deliveries");
                if(a.stopFirstSentNs==null) {
                    a.stopFirstSentNs=now();
                    event(s,"attempt_stop_sent","stop:"+id,id,null,null,"winner_attempt_no",a.cancelledBy,"via","heartbeat");
                }
                return new Ack(s.runId,s.events.size(),"STOP");
            }
            live(s,t,a);
            renew(a);a.renewals++;count(s,"lease_renewals");
            return new Ack(s.runId,s.events.size(),"RENEWED");
        });
    }
    /** A cancelled copy's worker reports that it stopped. Idempotent; only cancelled attempts may confirm. */
    public Ack stopped(StopConfirmation c) {
        return store.command(s->{
            ApiException.require(c!=null,"Stop confirmation required");
            var t=task(s,c.identity());var a=attempt(s,c.identity());
            if(a.state!=AttemptState.CANCELLED)throw ApiException.conflict("Only a cancelled attempt confirms a stop");
            if(a.stopConfirmation!=null) {
                if(!a.stopConfirmation.equals(c))throw ApiException.conflict("Conflicting stop confirmation");
                return a.stopConfirmAck;
            }
            ApiException.require(c.child_processes_alive()>=0 && c.stop_latency_ns()>=0,"Invalid stop confirmation");
            a.stopConfirmation=c;count(s,"stop_confirmations");
            discard(s,t,a);   // again: anything the copy uploaded before it stopped (a stale upload) is removed too
            long seq=event(s,"worker_stop_confirmed","stopped:"+c.identity(),c.identity(),null,null,"winner_attempt_no",a.cancelledBy,"interrupted",c.interrupted(),
                "child_processes_alive",c.child_processes_alive(),"stop_latency_ns",c.stop_latency_ns(),"task_state",t.state);
            return a.stopConfirmAck=new Ack(s.runId,seq,"CONFIRMED");
        });
    }
    private void validateReport(SchedulerState s,Report r) {
        ApiException.require(r!=null && r.outputs()!=null,"Report and outputs required");
        var t=task(s,r.identity());expire(s);var a=attempt(s,r.identity());
        ApiException.require(r.outcome()!=null && Set.of("SUCCESS","FAILURE").contains(r.outcome()),"Outcome must be SUCCESS or FAILURE");
        if(a.receipt!=null) {
            if(!a.receipt.equals(r))throw ApiException.conflict("Conflicting report for a terminal attempt");
            return;
        }
        live(s,t,a);
        if(r.outcome().equals("SUCCESS")) {
            if(a.state!=AttemptState.RUNNING)throw ApiException.conflict("Success requires RUNNING");
            ApiException.require(r.error()==null && r.outputs().keySet().equals(new HashSet<>(t.spec.outputs())),"Wrong success outputs/error");
            r.outputs().forEach((name,output)->{ManifestValidator.artifact(output);ApiException.require(output.key().equals(Model.prefix(r.identity())+name),"Output outside its attempt namespace");});
        } else {
            ApiException.require(r.outputs().isEmpty() && r.error()!=null && ManifestValidator.identifier(r.error().code()) &&
                r.error().message()!=null && r.error().message().length()<=2048,"Failure needs a bounded structured error and no outputs");
        }
    }
    /** Return cached receipt without touching storage; otherwise validate before external HEAD checks. */
    public Ack prepareReport(Report r) {
        return store.command(s->{validateReport(s,r);var a=attempt(s,r.identity());
            if(a.receipt==null)return null;return duplicate(s,a);});
    }
    private Ack duplicate(SchedulerState s,Attempt a) {
        count(s,"duplicate_reports");event(s,"completion_duplicate","report:"+a.identity,a.identity,null,null,"outcome",a.receipt.outcome(),"receipt_event_seq",a.reportAck.scheduler_event_seq());return a.reportAck;
    }
    public Ack report(Report r) {
        return store.command(s->{
            validateReport(s,r);var id=r.identity();var t=task(s,id);var a=attempt(s,id);
            if(a.receipt!=null)return duplicate(s,a);
            var j=s.jobs.get(id.job_id());String request="report:"+id;TaskState old=t.state;var ref=new TaskRef(id.job_id(),id.task_id());
            a.receipt=r;a.finishedNs=now();release(s,a);
            long seq;
            if(r.outcome().equals("FAILURE")) {
                a.state=AttemptState.FAILED;t.failures++;count(s,"explicit_failed_attempts");discard(s,t,a);
                boolean retryable=!Boolean.FALSE.equals(r.error().retryable());
                if(!retryable){t.permanentFailure=true;count(s,"permanent_failures");}
                var peers=t.live();
                if(!peers.isEmpty()) {
                    // The surviving copy may still win; a permanent failure is recorded and decides only if no copy is left.
                    if(a.role==AttemptRole.BACKUP)peers.getFirst().speculated=false;
                    state(s,t,liveState(t));
                    seq=event(s,"task_failed",request,id,null,null,"old_state",old,"new_state",t.state,"error",r.error(),"report",r,
                        "retryable",retryable,"failure_count",t.failures,"role",a.role,"peer_attempt_no",peers.getFirst().identity.attempt_no());
                } else if(!retryable || t.permanentFailure || (settings.maxTaskFailures()>0 && t.failures>=settings.maxTaskFailures())) {
                    seq=event(s,"task_failed",request,id,null,null,"old_state",old,"new_state",TaskState.FAILED,"error",r.error(),"report",r,
                        "retryable",retryable,"failure_count",t.failures,"role",a.role,"peer_attempt_no",null);
                    fail(s,j,t,request,t.permanentFailure?"PERMANENT_FAILURE":"RETRY_LIMIT");
                } else {
                    seq=event(s,"task_failed",request,id,null,null,"old_state",old,"new_state",TaskState.READY,"error",r.error(),"report",r,
                        "retryable",retryable,"failure_count",t.failures,"role",a.role,"peer_attempt_no",null);
                    s.backupWanted.remove(ref);
                    ready(s,id.job_id(),t,request,old);
                }
            } else {
                // The single accepted success: chosen here, atomically, after the outputs were verified outside the lock.
                var losers=t.live().stream().filter(x->x!=a).toList();
                a.state=AttemptState.SUCCEEDED;state(s,t,TaskState.SUCCEEDED);t.acceptedOutputs=r.outputs();t.winner=id.attempt_no();
                count(s,"accepted_logical_successes");s.backupWanted.remove(ref);
                boolean raced=t.attempts.stream().anyMatch(x->x.role==AttemptRole.BACKUP);
                if(raced)count(s,a.role==AttemptRole.BACKUP?"backup_wins":"original_wins");
                long run=a.finishedNs-a.startedNs;var window=s.runTimes.computeIfAbsent(comparable(t.spec),k->new ArrayDeque<>());
                if(window.size()>=settings.minSamples())observeSpeed(s,id.worker_session_id(),(double)run/Math.max(1,median(window)));
                window.addLast(run);if(window.size()>RUNTIME_WINDOW)window.removeFirst();
                seq=event(s,"task_succeeded",request,id,null,null,"old_state",old,"new_state",t.state,"outputs",t.acceptedOutputs,"report",r,
                    "role",a.role,"winner_attempt_no",id.attempt_no(),"cancelled_attempt_nos",losers.stream().map(x->x.identity.attempt_no()).toList(),"run_ns",run);
                for(var loser:losers) {
                    loser.state=AttemptState.CANCELLED;loser.cancelledBy=id.attempt_no();loser.finishedNs=now();release(s,loser);count(s,"attempts_cancelled");discard(s,t,loser);
                    if(loser.startedNs!=null && !window.isEmpty())observeSpeed(s,loser.identity.worker_session_id(),(double)(loser.finishedNs-loser.startedNs)/Math.max(1,median(window)));
                    event(s,"attempt_cancelled",request,loser.identity,null,null,"reason","PEER_WON","winner_attempt_no",id.attempt_no(),"role",loser.role,
                        "started",loser.startedNs!=null,"running_ns",loser.startedNs==null?null:loser.finishedNs-loser.startedNs);
                }
                // Dependency release: each edge is satisfied once, by the accepted success; a child becomes READY
                // when its last parent succeeds, and binds its inputs to these exact output keys at assignment.
                for(String childId:t.children) {
                    var child=j.tasks.get(childId);
                    if(child.state==TaskState.CANCELLED)continue;
                    if(child.satisfied.add(id.task_id()))event(s,"dependency_satisfied",request,null,id.job_id(),childId,"parent_id",id.task_id(),"parent_success_event_seq",seq,"parent_attempt_no",id.attempt_no());
                    if(child.state==TaskState.BLOCKED && child.satisfied.size()==child.spec.parents().size())ready(s,id.job_id(),child,request,TaskState.BLOCKED);
                }
                if(j.state!=JobState.FAILED && j.tasks.values().stream().allMatch(x->x.state==TaskState.SUCCEEDED)) {
                    j.state=JobState.SUCCEEDED;j.completedNs=now();sample(s.jobDurations,j.completedNs-j.acceptedNs);
                    event(s,"job_completed",request,null,id.job_id(),null,"state",j.state,"accepted_elapsed_ns",j.acceptedNs,"completed_elapsed_ns",j.completedNs);
                }
            }
            return a.reportAck=new Ack(s.runId,seq,"ACCEPTED");
        });
    }
    /** No copy is left and the failure is final: fail the task and its job, and cancel the task's blocked descendants. */
    private void fail(SchedulerState s,Job j,Task t,String request,String reason) {
        var job=j.manifest.job_id();
        state(s,t,TaskState.FAILED);count(s,"failed_tasks");s.backupWanted.remove(new TaskRef(job,t.spec.task_id()));
        if(j.state!=JobState.FAILED && j.state!=JobState.SUCCEEDED) {
            j.state=JobState.FAILED;j.failedNs=now();j.failedTaskId=t.spec.task_id();count(s,"failed_jobs");
            event(s,"job_failed",request,null,job,null,"state",j.state,"failed_task_id",t.spec.task_id(),"reason",reason,
                "accepted_elapsed_ns",j.acceptedNs,"failed_elapsed_ns",j.failedNs);
        }
        var pending=new ArrayDeque<>(t.children);var seen=new HashSet<String>();
        while(!pending.isEmpty()) {
            String name=pending.remove();if(!seen.add(name))continue;var d=j.tasks.get(name);
            if(d.state==TaskState.BLOCKED||d.state==TaskState.READY) {
                TaskState old=d.state;if(old==TaskState.READY)s.ready.remove(new TaskRef(job,name));
                state(s,d,TaskState.CANCELLED);count(s,"cancelled_tasks");
                event(s,"task_cancelled",request,null,job,name,"old_state",old,"new_state",d.state,"reason","ANCESTOR_FAILED","failed_task_id",t.spec.task_id());
            }
            pending.addAll(d.children);
        }
    }
    public void rejected(Identity id,String code) {
        store.command(s->{count(s,"rejected_reports");event(s,"report_rejected",null,id,null,null,"error_code",code);return null;});
    }
    public Map<String,Object> snapshot(UUID jobId) {
        return store.command(s->{
            var j=s.jobs.get(jobId);if(j==null)throw new ApiException(404,"JOB_NOT_FOUND","Unknown job in current run");
            var tasks=new TreeMap<String,Object>();var counts=new TreeMap<String,Long>();
            for(var t:j.tasks.values()) {
                counts.merge(t.state.name(),1L,Long::sum);
                var attempts=t.attempts.stream().map(a->{
                    var m=new LinkedHashMap<String,Object>(map("identity",a.identity,"state",a.state,"role",a.role,"backup_of_attempt_no",a.backupOf,
                        "ready_elapsed_ns",a.readyNs,"assigned_elapsed_ns",a.assignedNs,"started_elapsed_ns",a.startedNs,"finished_elapsed_ns",a.finishedNs,
                        "start_receipt",a.startAck,"report_receipt",a.receipt,"report_ack",a.reportAck,
                        "last_alive_elapsed_ns",a.lastAliveNs,"lease_deadline_elapsed_ns",a.leaseDeadlineNs,"lease_renewals",a.renewals));
                    m.putAll(map("output_prefix",Model.prefix(a.identity),"inputs",a.inputs,"cancelled_by_attempt_no",a.cancelledBy,
                        "stop_first_sent_elapsed_ns",a.stopFirstSentNs,"stop_deliveries",a.stopDeliveries,"stop_confirmation",a.stopConfirmation));
                    return Collections.unmodifiableMap(m);}).toList();
                var live=t.live();
                var fields=new LinkedHashMap<String,Object>(map("state",t.state,"parents",t.spec.parents(),"satisfied_parents",List.copyOf(t.satisfied),
                    "ready_seq",t.readySeq,"owner",live.isEmpty()?null:live.getFirst().identity.worker_session_id(),
                    "owners",live.stream().map(a->a.identity.worker_session_id()).toList(),
                    "attempt_no",t.attempts.size(),"attempts",attempts,"outputs",t.acceptedOutputs));
                var sp=t.speculation;
                fields.putAll(map("winner_attempt_no",t.winner,"failure_count",t.failures,"permanent_failure",t.permanentFailure,
                    "speculation",sp==null?null:map("attempt_no",sp.attemptNo(),"threshold_ns",sp.thresholdNs(),"basis",sp.basis(),"samples",sp.samples(),
                        "running_ns",sp.runningNs(),"triggered_elapsed_ns",sp.triggeredNs())));
                tasks.put(t.spec.task_id(),Collections.unmodifiableMap(fields));
            }
            var outputs=new TreeMap<String,Artifact>();
            if(j.state==JobState.SUCCEEDED)j.manifest.final_outputs().forEach((name,b)->outputs.put(name,j.tasks.get(b.task_id()).acceptedOutputs.get(b.output_name())));
            var body=new LinkedHashMap<String,Object>(map("scheduler_run_id",s.runId,"job_id",jobId,"state",j.state,"accepted_elapsed_ns",j.acceptedNs,"completed_elapsed_ns",j.completedNs,
                "duration_ns",j.completedNs==null?null:j.completedNs-j.acceptedNs,"tasks",tasks,"counts",counts,"outputs",outputs,"snapshot_event_seq",s.events.size()));
            body.putAll(map("failed_elapsed_ns",j.failedNs,"failed_task_id",j.failedTaskId));
            return Collections.unmodifiableMap(body);
        });
    }
    public Map<String,Object> events(long after,int limit) {
        ApiException.require(after>=0 && limit>=1 && limit<=1000,"Invalid event cursor or limit");
        return store.command(s->{int start=(int)Math.min(after,s.events.size()),end=Math.min(start+limit,s.events.size());
            return map("scheduler_run_id",s.runId,"events",List.copyOf(s.events.subList(start,end)),"next_after",end,"has_more",end<s.events.size());});
    }
    /**
     * Metrics hold the lock only to copy bounded data: fixed counters, per-state gauges kept up to date
     * on every transition, and sample windows capped at METRIC_WINDOW. Percentiles are computed after
     * the lock is released, so a long run cannot stall heartbeats behind a metrics read (Team 1 §4.5.5).
     */
    public Map<String,Object> metrics() {
        record Copy(UUID run,long seq,Map<String,Long> counters,Map<String,Long> gauges,int ready,int active,long backups,
                    long[] jobs,long[] latency,long[] recovery,Map<String,Object> polling,Map<String,Object> speed) {}
        var c=store.command(s->{
            var counters=new TreeMap<String,Long>();for(String k:COUNTERS)counters.put(k,s.counters.getOrDefault(k,0L));
            var gauges=new TreeMap<String,Long>();for(var state:TaskState.values())gauges.put(state.name(),s.taskStates.getOrDefault(state,0L));
            var speed=new TreeMap<String,Object>();
            s.sessionSpeed.forEach((session,p)->speed.put(session.toString(),map("run_time_ratio",p[0],"samples",(long)p[1],"suspected_slow",suspectedSlow(s,session))));
            return new Copy(s.runId,s.events.size(),counters,gauges,s.ready.size(),s.active.size(),liveBackups(s),
                toArray(s.jobDurations),toArray(s.schedulingLatency),toArray(s.leaseRecovery),polling(s),speed);
        });
        return map("scheduler_run_id",c.run(),"scheduler_event_seq",c.seq(),"lease_ns",settings.leaseNs(),"settings",settings.describe(),"counters",c.counters(),
            "tasks_by_state",c.gauges(),"ready_queue_length",c.ready(),"active_attempts",c.active(),"live_backups",c.backups(),
            "job_duration_ns",summary(c.jobs()),"scheduling_latency_ns",summary(c.latency()),"lease_recovery_ns",summary(c.recovery()),
            "metric_window",METRIC_WINDOW,"polling",c.polling(),"worker_speed",c.speed());
    }
    private static long[] toArray(ArrayDeque<Long> window) {return window.stream().mapToLong(Long::longValue).toArray();}
    private Map<String,Object> polling(SchedulerState s) {
        var out=new TreeMap<String,Object>();
        s.polling.forEach((session,p)->out.put(session.toString(),map("empty_claims",p[0],"last_empty_claim_elapsed_ns",p[1])));
        return out;
    }
    private static Map<String,Object> summary(long[] values) {
        Arrays.sort(values);int n=values.length;
        return map("count",n,"p50",n==0?null:values[(int)Math.ceil(n*.50)-1],"p95",n==0?null:values[(int)Math.ceil(n*.95)-1],"p99",n==0?null:values[(int)Math.ceil(n*.99)-1]);
    }
}
