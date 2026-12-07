package edu.vt.dag;

import java.io.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static edu.vt.dag.Model.*;

public final class WorkerMain {
    private final String scheduler=HttpSupport.env("SCHEDULER_URL","http://localhost:8080");
    private final ArtifactClient artifacts=new ArtifactClient(HttpSupport.env("ARTIFACT_BASE_URL","http://localhost:8081"));
    private final Transport transport=new Transport();
    private final long origin=System.nanoTime();
    private final boolean hooks=Boolean.parseBoolean(HttpSupport.env("ENABLE_TEST_HOOKS","false"));
    /**
     * MS5 experiment setting, read only by the worker: every operation takes this many times as long
     * (the extra time is an interruptible wait after the real work). Heartbeats are unaffected, so a
     * slowed worker looks healthy to the lease protocol; the scheduler must infer slowness itself.
     */
    private final double slowdown=Double.parseDouble(HttpSupport.env("WORKER_SLOWDOWN","1"));
    private UUID run,session=UUID.randomUUID();
    private volatile long heartbeatMs=1000;
    private long sequence;
    private volatile boolean stopping;
    private static final class RunChanged extends Exception {}
    /** The scheduler revoked (or will not renew) this attempt's lease, or told it to stop; end the attempt without reporting. */
    private static final class LeaseLost extends Exception {final String stage;LeaseLost(String stage){super(stage);this.stage=stage;}}
    /** Per-attempt lease bookkeeping shared by the heartbeat thread and the attempt thread. */
    private static final class Lease {
        final Identity id;
        final AtomicBoolean lost=new AtomicBoolean(),finished=new AtomicBoolean(),stop=new AtomicBoolean();
        volatile Future<?> operation;
        volatile long stopReceivedNs;
        Lease(Identity id){this.id=id;}
        void check(String stage)throws LeaseLost {if(lost.get())throw new LeaseLost(stage);}
    }
    private synchronized void event(String type,Identity id,Object... pairs) {
        var e=new LinkedHashMap<String,Object>();
        e.put("schema_version",1);e.put("scheduler_run_id",run);e.put("producer","worker");e.put("producer_seq",++sequence);
        e.put("utc_timestamp",Instant.now().toString());e.put("elapsed_ns",System.nanoTime()-origin);e.put("event_type",type);
        e.put("worker_session_id",session);e.put("job_id",id==null?null:id.job_id());e.put("task_id",id==null?null:id.task_id());e.put("attempt_no",id==null?null:id.attempt_no());
        e.put("request_id",id==null?null:id.toString());for(int i=0;i<pairs.length;i+=2)e.put((String)pairs[i],pairs[i+1]);System.out.println(Json.string(e));
    }
    private UUID health()throws IOException,InterruptedException {
        var r=transport.request("GET",scheduler+"/v1/health",null);Transport.ok(r);
        var body=Json.MAPPER.readTree(r.body());
        // Lease adequacy by construction: renew five times per scheduler lease unless explicitly overridden.
        String configured=System.getenv("HEARTBEAT_INTERVAL_MS");
        heartbeatMs=configured!=null?Long.parseLong(configured):body.has("lease_timeout_ms")?Math.max(50,body.get("lease_timeout_ms").asLong()/5):1000;
        return UUID.fromString(body.get("scheduler_run_id").asText());
    }
    private void checkRun()throws RunChanged,InterruptedException {
        try{if(!health().equals(run))throw new RunChanged();}catch(IOException|ApiException ignored){}
    }
    /**
     * The stop instruction (MS5): a cancelled copy learns it lost on its next contact, whether a heartbeat
     * (disposition STOP) or a start/report (409 ATTEMPT_CANCELLED). The operation thread is interrupted,
     * which also kills any child process (Operations.command), and the attempt ends without a report.
     */
    private void stop(Lease lease,String via,Long ackSeq) {
        if(!lease.stop.compareAndSet(false,true))return;
        lease.stopReceivedNs=System.nanoTime();
        event("worker_stop_received",lease.id,"via",via,"ack_scheduler_event_seq",ackSeq);
        lease.lost.set(true);
        var operation=lease.operation;if(operation!=null)operation.cancel(true);
    }
    private static boolean cancelledReply(HttpResponse<byte[]> r) {return r.statusCode()==409 && new String(r.body()).contains("\"ATTEMPT_CANCELLED\"");}
    private HttpResponse<byte[]> retry(String path,Object body,Lease lease)throws InterruptedException,RunChanged,LeaseLost {
        for(int failures=0;;failures++) {
            if(lease!=null)lease.check(path);
            try{
                var r=transport.request("POST",scheduler+path,body);
                if(!r.headers().firstValue("X-Scheduler-Run-Id").orElse(run.toString()).equals(run.toString()))throw new RunChanged();
                if(lease!=null && cancelledReply(r)){stop(lease,path,null);lease.check(path);}
                if(r.statusCode()<500){Transport.ok(r);return r;}
            }catch(IOException ignored){}
            checkRun();Thread.sleep(Transport.backoff(failures));
        }
    }
    private Artifact upload(String key,Operations.Product p,Lease lease)throws InterruptedException,RunChanged,IOException,LeaseLost {
        for(int failures=0;;failures++) {
            lease.check("upload");
            try{return artifacts.put(key,p.file(),p.mediaType());}
            catch(ApiException e){if(e.status<500)throw e;}
            catch(IOException e){if(!Files.exists(p.file()))throw e;}
            checkRun();Thread.sleep(Transport.backoff(failures));
        }
    }
    /** One renewal. Only the scheduler decides expiry: a lost heartbeat changes nothing here; a 409 revokes the lease; STOP stops the copy. */
    private void beat(Identity id,Lease lease) {
        if(lease.lost.get()||lease.finished.get())return;
        try{
            var r=transport.request("POST",scheduler+"/v1/attempts/heartbeat",id);
            boolean otherRun=!r.headers().firstValue("X-Scheduler-Run-Id").orElse(run.toString()).equals(run.toString());
            if(r.statusCode()==200 && !otherRun) {
                var ack=Json.read(r.body(),Ack.class);
                if("STOP".equals(ack.disposition()) && !lease.finished.get())stop(lease,"heartbeat",ack.scheduler_event_seq());
            } else if((r.statusCode()==409||otherRun) && !lease.finished.get() && lease.lost.compareAndSet(false,true)) {
                event("worker_lease_lost",id,"status",r.statusCode(),"response",new String(r.body()));
                var operation=lease.operation;if(operation!=null)operation.cancel(true);
            }
        }catch(IOException|ApiException ignored){}
        catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
    /** Test-only stall points (ENABLE_TEST_HOOKS): the harness kills, pauses, or partitions the worker while it waits here. */
    private void gate(String stage,Identity id,Ack ack,Lease lease)throws InterruptedException,LeaseLost {
        if(!hooks || !id.task_id().equals(HttpSupport.env("TEST_GATE_TASK","")) || !stage.equals(HttpSupport.env("TEST_GATE_STAGE","operation")))return;
        event("worker_test_gate_entered",id,"stage",stage,"ack_scheduler_event_seq",ack==null?null:ack.scheduler_event_seq());
        while(true){lease.check(stage);Thread.sleep(200);}
    }
    /** Failures that another attempt cannot fix (bad input bytes, unsupported or deterministic media errors) are permanent. */
    static boolean retryable(Throwable cause) {
        if(cause instanceof ArithmeticException || cause instanceof ApiException a && a.status<500)return false;
        String m=String.valueOf(cause.getMessage());
        return !(m.startsWith("Unsupported operation") || m.startsWith("Media operation failed") || m.startsWith("Unreadable video")
            || m.startsWith("Invalid operation output") || m.startsWith("Controlled permanent failure"));
    }
    private void attempt(Assignment a)throws Exception {
        var id=a.identity();var lease=new Lease(id);
        var heart=Executors.newSingleThreadScheduledExecutor();
        heart.scheduleWithFixedDelay(()->beat(id,lease),heartbeatMs,heartbeatMs,TimeUnit.MILLISECONDS);
        var executor=Executors.newSingleThreadExecutor();
        Path dir=Files.createTempDirectory("dag-attempt-");
        boolean terminated=false;
        try {
            gate("before_start",id,null,lease);
            var ack=Json.read(retry("/v1/attempts/start",id,lease).body(),Ack.class);
            event("worker_operation_started",id,"ack_scheduler_event_seq",ack.scheduler_event_seq(),"slowdown",slowdown);
            var future=executor.submit(()->{
                gate("operation",id,ack,lease);
                if(hooks && id.attempt_no()==1 && id.task_id().equals(HttpSupport.env("TEST_FAIL_FIRST_TASK",""))) throw new IOException("Controlled attempt-1 failure");
                if(hooks && id.task_id().equals(HttpSupport.env("TEST_FAIL_PERMANENT_TASK",""))) throw new IOException("Controlled permanent failure");
                long begin=System.nanoTime();
                var products=new Operations(artifacts).execute(a,dir);
                long base=System.nanoTime()-begin;
                if(slowdown>1)TimeUnit.NANOSECONDS.sleep(Math.round((slowdown-1)*base));
                event("worker_operation_finished",id,"base_elapsed_ns",base,"elapsed_ns_total",System.nanoTime()-begin,"slowdown",slowdown);
                return products;
            });
            lease.operation=future;
            if(lease.lost.get())future.cancel(true);
            Map<String,Operations.Product> products=null;Failure failure=null;
            try{products=future.get(HttpSupport.envInt("OPERATION_TIMEOUT_MS",30000),TimeUnit.MILLISECONDS);}
            catch(CancellationException e){lease.check("operation");throw e;}
            catch(TimeoutException e){future.cancel(true);failure=new Failure("OPERATION_TIMEOUT","Local operation exceeded its timeout",true);}
            catch(ExecutionException e){
                lease.check("operation");
                String message=e.getCause().toString();
                failure=new Failure("OPERATION_FAILED",message.substring(0,Math.min(2048,message.length())),retryable(e.getCause()));
            }
            if(failure!=null) {
                event("worker_operation_failed",id,"error",failure);
                retry("/v1/attempts/report",new Report(id,"FAILURE",Map.of(),failure),lease);
            } else {
                var outputs=new TreeMap<String,Artifact>();
                for(var e:products.entrySet())outputs.put(e.getKey(),upload(a.output_prefix()+e.getKey(),e.getValue(),lease));
                gate("before_report",id,ack,lease);
                var report=new Report(id,"SUCCESS",outputs,null);
                event("worker_report_sent",id,"report",report);
                retry("/v1/attempts/report",report,lease);
            }
            lease.finished.set(true);
        } catch(LeaseLost e) {
            event("worker_attempt_abandoned",id,"stage",e.stage,"stopped",lease.stop.get());
        } finally {
            lease.finished.set(true);heart.shutdownNow();executor.shutdownNow();
            terminated=executor.awaitTermination(5,TimeUnit.SECONDS);
            if(lease.stop.get())confirmStop(lease,terminated);
            try(var paths=Files.walk(dir)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
        if(!terminated)throw new IOException("Operation did not stop; worker refuses another attempt");
    }
    /** Log and report what the stop did. Best effort: the scheduler has already rejected this copy whatever happens here. */
    private void confirmStop(Lease lease,boolean terminated) {
        var operation=lease.operation;boolean interrupted=operation!=null && operation.isCancelled();
        int children=Operations.liveChildren();long latency=System.nanoTime()-lease.stopReceivedNs;
        event("worker_operation_stopped",lease.id,"interrupted",interrupted,"operation_terminated",terminated,"child_processes_alive",children,"stop_latency_ns",latency);
        try{transport.request("POST",scheduler+"/v1/attempts/stopped",new StopConfirmation(lease.id,interrupted,children,latency));}
        catch(IOException ignored){}
        catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
    private void loop()throws Exception {
        while(!stopping) {
            try{
                if(run==null){try{run=health();event("worker_session_started",null,"heartbeat_interval_ms",heartbeatMs,"slowdown",slowdown);}catch(IOException|ApiException e){Thread.sleep(100);continue;}}
                var claim=new Claim(run,session,UUID.randomUUID());
                var r=retry("/v1/work/claim",claim,null);
                if(r.statusCode()==204){event("work_empty",null,"request_id",claim.claim_id());Thread.sleep(HttpSupport.envInt("POLL_INTERVAL_MS",100));continue;}
                var a=Json.read(r.body(),Assignment.class);
                if(a.disposition().equals("EXECUTE")) {
                    // A stale, conflicting, or expired-lease rejection ends this attempt only; the worker keeps its slot and claims again.
                    try{attempt(a);}catch(ApiException e){event("attempt_rejected",a.identity(),"status",e.status,"code",e.code,"message",e.getMessage());}
                }
            }catch(RunChanged e){event("scheduler_run_changed",null);run=null;session=UUID.randomUUID();}
            catch(LeaseLost e){throw new IllegalStateException("Lease loss outside an attempt",e);}
            catch(ApiException e){event("request_rejected",null,"status",e.status,"code",e.code,"message",e.getMessage());Thread.sleep(HttpSupport.envInt("POLL_INTERVAL_MS",100));}
        }
    }
    public static void main(String[] args)throws Exception {
        var worker=new WorkerMain();var thread=Thread.currentThread();
        if(!(worker.slowdown>=1.0))throw new IllegalArgumentException("WORKER_SLOWDOWN must be at least 1");
        Runtime.getRuntime().addShutdownHook(new Thread(()->{worker.stopping=true;thread.interrupt();}));
        // Only the Hokea role wrapper enables this readiness-only port. No task-control endpoint.
        if(System.getenv("HOKEA_HEALTH_PORT")!=null)HttpSupport.serve(HttpSupport.envInt("HOKEA_HEALTH_PORT",8000),ex->{HttpSupport.method(ex,"GET");if(!Set.of("/health","/v1/health").contains(ex.getRequestURI().getPath()))throw new ApiException(404,"NOT_FOUND","Health only");HttpSupport.send(ex,200,Map.of("ready",true));});
        try{worker.loop();}catch(InterruptedException e){if(!worker.stopping)throw e;}
    }
}
