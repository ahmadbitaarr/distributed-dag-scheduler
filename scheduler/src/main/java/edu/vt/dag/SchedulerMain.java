package edu.vt.dag;

import java.util.*;
import java.util.concurrent.*;
import static edu.vt.dag.Model.*;

public final class SchedulerMain {
    static double envDouble(String name,double fallback) {return Double.parseDouble(System.getenv().getOrDefault(name,""+fallback));}
    /**
     * Settings come from the environment. Speculation is off unless SPECULATION_ENABLED=true, so MS3
     * deployments and tests behave exactly as before; MS5 runs turn it on in both benchmark fleets.
     */
    static SchedulerCore.Settings settings() {
        long leaseMs=HttpSupport.envInt("LEASE_TIMEOUT_MS",5000);
        if(leaseMs<=0)throw new IllegalArgumentException("LEASE_TIMEOUT_MS must be positive");
        var s=SchedulerCore.Settings.ms3(TimeUnit.MILLISECONDS.toNanos(leaseMs)).withMaxTaskFailures(HttpSupport.envInt("MAX_TASK_FAILURES",0))
            .withReclaim(Boolean.parseBoolean(HttpSupport.env("RECLAIM_OBJECTS","false")));
        if(Boolean.parseBoolean(HttpSupport.env("SPECULATION_ENABLED","false")))
            s=s.withSpeculation(envDouble("SPECULATION_MULTIPLIER",1.5),TimeUnit.MILLISECONDS.toNanos(HttpSupport.envInt("SPECULATION_MIN_MS",200)),
                TimeUnit.MILLISECONDS.toNanos(HttpSupport.envInt("SPECULATION_FALLBACK_MS",2000)),HttpSupport.envInt("SPECULATION_MIN_SAMPLES",3),
                HttpSupport.envInt("SPECULATION_MAX_BACKUPS",2)).withSlowGrace(TimeUnit.MILLISECONDS.toNanos(HttpSupport.envInt("SPECULATION_SLOW_GRACE_MS",300)));
        return s;
    }
    public static void main(String[] args) throws Exception {
        var settings=settings();long scanMs=HttpSupport.envInt("LEASE_SCAN_MS",100);
        if(scanMs<=0)throw new IllegalArgumentException("LEASE_SCAN_MS must be positive");
        long leaseMs=TimeUnit.NANOSECONDS.toMillis(settings.leaseNs());
        var core=new SchedulerCore(new MemoryStateStore(),System::nanoTime,settings);var artifacts=new ArtifactClient(HttpSupport.env("ARTIFACT_BASE_URL","http://localhost:8081"));
        HttpSupport.serve(HttpSupport.envInt("PORT",8080),ex->{
            ex.getResponseHeaders().set("X-Scheduler-Run-Id",core.runId().toString());
            String path=ex.getRequestURI().getPath();
            switch(path) {
                case "/health", "/v1/health" -> {HttpSupport.method(ex,"GET");HttpSupport.send(ex,200,SchedulerCore.map("ready",true,"scheduler_run_id",core.runId(),"lease_timeout_ms",leaseMs,
                    "scan_interval_ms",scanMs,"settings",settings.describe()));}
                case "/v1/jobs" -> {
                    HttpSupport.method(ex,"POST");var r=HttpSupport.body(ex,Submission.class);ApiException.require(r!=null,"Submission required");ManifestValidator.validate(r.manifest());
                    var result=core.submissionReplay(r);
                    if(result==null) {
                        for(var t:r.manifest().tasks())for(var b:t.inputs().values())if(b.source()!=null)artifacts.verify(b.source());
                        result=core.submit(r);
                    }
                    HttpSupport.send(ex,result.status(),result.body());
                }
                case "/v1/work/claim" -> {HttpSupport.method(ex,"POST");var a=core.claim(HttpSupport.body(ex,Claim.class));HttpSupport.send(ex,a==null?204:200,a);}
                case "/v1/attempts/start" -> {HttpSupport.method(ex,"POST");var id=HttpSupport.body(ex,Identity.class);try{HttpSupport.send(ex,200,core.start(id));}catch(ApiException e){core.rejected(id,e.code);throw e;}}
                // 200 RENEWED renews the lease; 200 STOP tells a cancelled (losing) copy to stop; 409 means the lease is gone.
                case "/v1/attempts/heartbeat" -> {HttpSupport.method(ex,"POST");HttpSupport.send(ex,200,core.heartbeat(HttpSupport.body(ex,Identity.class)));}
                case "/v1/attempts/stopped" -> {HttpSupport.method(ex,"POST");HttpSupport.send(ex,200,core.stopped(HttpSupport.body(ex,StopConfirmation.class)));}
                case "/v1/attempts/report" -> {
                    HttpSupport.method(ex,"POST");var r=HttpSupport.body(ex,Report.class);
                    try {
                        // Outputs are verified (HEAD: length, SHA-256, media type) outside the scheduler lock, then the
                        // report is re-validated and the winner chosen inside one command, so a peer that won meanwhile
                        // turns this report into 409 ATTEMPT_CANCELLED.
                        var ack=core.prepareReport(r);
                        if(ack==null) {if(r.outcome().equals("SUCCESS"))for(var a:r.outputs().values())artifacts.verify(a);ack=core.report(r);}
                        HttpSupport.send(ex,200,ack);
                    } catch(ApiException e){core.rejected(r==null?null:r.identity(),e.code);throw e;}
                }
                case "/v1/events" -> {
                    HttpSupport.method(ex,"GET");long after=0;int limit=1000;
                    try {String q=ex.getRequestURI().getQuery();if(q!=null)for(String part:q.split("&")){var kv=part.split("=",2);if(kv.length!=2)throw new NumberFormatException();switch(kv[0]){case "after"->after=Long.parseLong(kv[1]);case "limit"->limit=Integer.parseInt(kv[1]);default->throw ApiException.bad("Unknown query field");}}}
                    catch(NumberFormatException e){throw ApiException.bad("Invalid cursor");}
                    HttpSupport.send(ex,200,core.events(after,limit));
                }
                case "/v1/metrics" -> {HttpSupport.method(ex,"GET");HttpSupport.send(ex,200,core.metrics());}
                default -> {
                    if(path.startsWith("/v1/jobs/")) {
                        HttpSupport.method(ex,"GET");UUID id;try{id=UUID.fromString(path.substring(9));}catch(IllegalArgumentException e){throw ApiException.bad("Invalid job UUID");}
                        HttpSupport.send(ex,200,core.snapshot(id));
                    } else throw new ApiException(404,"NOT_FOUND","Unknown endpoint");
                }
            }
        });
        var exporter=Executors.newSingleThreadScheduledExecutor();
        long[] cursor={0};
        Runnable drain=()->{boolean more;do{var page=core.events(cursor[0],1000);for(Object event:(List<?>)page.get("events"))System.out.println(Json.string(event));cursor[0]=((Number)page.get("next_after")).longValue();more=(boolean)page.get("has_more");}while(more);};
        exporter.scheduleWithFixedDelay(drain,0,50,TimeUnit.MILLISECONDS);
        // The scan does not wait for a claim: it requeues orphaned tasks within LEASE_SCAN_MS of their deadline and,
        // with speculation on, marks stragglers within LEASE_SCAN_MS of crossing their threshold.
        var scanner=Executors.newSingleThreadScheduledExecutor();
        scanner.scheduleWithFixedDelay(()->{try{core.expireLeases();}catch(RuntimeException e){System.err.println(Json.string(Map.of("event_type","lease_scan_error","message",e.toString())));}},scanMs,scanMs,TimeUnit.MILLISECONDS);
        // Space recovery, outside the scheduler lock: delete the queued objects of copies that can never be accepted.
        // A store that is down keeps its keys queued; a key that is already gone is simply counted.
        var collector=Executors.newSingleThreadScheduledExecutor();
        collector.scheduleWithFixedDelay(()->{
            try {
                var keys=core.drainGarbage(500);if(keys.isEmpty())return;
                long deleted=0,absent=0;var retry=new ArrayList<String>();
                for(String key:keys) {
                    try{if(artifacts.delete(key))deleted++;else absent++;}
                    catch(ApiException e){if(e.status>=500)retry.add(key);else absent++;}
                    catch(java.io.IOException e){retry.add(key);}
                }
                core.garbageResult(deleted,absent,retry);
            } catch(InterruptedException e){Thread.currentThread().interrupt();}
            catch(RuntimeException e){System.err.println(Json.string(Map.of("event_type","garbage_collection_error","message",e.toString())));}
        },500,500,TimeUnit.MILLISECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(()->{scanner.shutdownNow();collector.shutdownNow();exporter.shutdown();try{exporter.awaitTermination(1,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}drain.run();}));
    }
}
