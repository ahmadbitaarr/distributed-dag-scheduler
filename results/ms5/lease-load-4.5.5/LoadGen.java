import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Team 1 §4.5.5 load: W worker clients run the real claim → start → heartbeat (every lease/5) → upload → report
 * protocol against a live scheduler and store, while O observer clients poll GET /v1/metrics. It records
 * client-side round trips, the gap between successive lease renewals of each attempt, lost leases and progress.
 * Usage: LoadGen <scheduler> <store> <workers> <observers> <jobs> <tasksPerJob> <delayMs> <observerIntervalMs> <out.json> <maxSeconds>
 */
@SuppressWarnings("unchecked")
public class LoadGen {
    static final ObjectMapper M = new ObjectMapper();
    static HttpClient http;
    static String sched, store;
    static long total;
    static final Map<String, List<Long>> rtt = new ConcurrentHashMap<>();
    static final Map<String, AtomicLong> counts = new ConcurrentSkipListMap<>();
    static final List<Long> gaps = Collections.synchronizedList(new ArrayList<>());
    static final List<Long> successNs = Collections.synchronizedList(new ArrayList<>());
    static final AtomicLong accepted = new AtomicLong();
    static volatile long doneNs = 0;
    static volatile boolean stop = false;

    record Resp(int status, Map<String, Object> body) {}

    static void add(String k, long v) { rtt.computeIfAbsent(k, x -> Collections.synchronizedList(new ArrayList<>())).add(v); }
    static void inc(String k) { counts.computeIfAbsent(k, x -> new AtomicLong()).incrementAndGet(); }

    static Resp call(String method, String url, Object body, String metric) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30));
        if (body == null) b.method(method, HttpRequest.BodyPublishers.noBody());
        else b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofByteArray(M.writeValueAsBytes(body)));
        long t0 = System.nanoTime();
        HttpResponse<byte[]> r;
        try { r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray()); }
        catch (java.io.IOException e) { add(metric, System.nanoTime() - t0); inc(metric + "_io_error"); return new Resp(-1, Map.of()); }
        add(metric, System.nanoTime() - t0);
        Map<String, Object> m = Map.of();
        if (r.body().length > 0 && r.body()[0] == '{') m = M.readValue(r.body(), Map.class);
        return new Resp(r.statusCode(), m);
    }

    static int upload(String key, byte[] bytes, String sha) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(store + "/v1/objects/" + key)).timeout(Duration.ofSeconds(30))
            .header("X-Content-SHA256", sha).header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        long t0 = System.nanoTime();
        var r = http.send(req, HttpResponse.BodyHandlers.discarding());
        add("upload", System.nanoTime() - t0);
        return r.statusCode();
    }

    static void worker(UUID runId, long leaseMs) {
        UUID session = UUID.randomUUID();
        long every = TimeUnit.MILLISECONDS.toNanos(Math.max(1, leaseMs / 5)), leaseNs = TimeUnit.MILLISECONDS.toNanos(leaseMs);
        while (!stop) {
            try {
                var c = call("POST", sched + "/v1/work/claim", Map.of("scheduler_run_id", runId, "worker_session_id", session, "claim_id", UUID.randomUUID()), "claim");
                if (c.status() == 204) { inc("empty_claims"); Thread.sleep(100); continue; }
                if (c.status() != 200) { inc("claim_status_" + c.status()); Thread.sleep(100); continue; }
                var id = (Map<String, Object>) c.body().get("identity");
                String prefix = (String) c.body().get("output_prefix");
                int delay = ((Number) ((Map<String, Object>) ((Map<String, Object>) c.body().get("task")).get("parameters")).get("delay_ms")).intValue();
                var s = call("POST", sched + "/v1/attempts/start", id, "start");
                if (s.status() != 200) { inc("start_rejected_" + s.status()); continue; }
                long last = System.nanoTime(), end = last + delay * 1_000_000L, next = last + every;
                boolean lost = false;
                while (true) {
                    long now = System.nanoTime(), wake = Math.min(next, end);
                    if (wake > now) Thread.sleep((wake - now) / 1_000_000, (int) ((wake - now) % 1_000_000));
                    if (System.nanoTime() >= end) break;
                    var h = call("POST", sched + "/v1/attempts/heartbeat", id, "heartbeat");
                    long t = System.nanoTime();
                    if (h.status() == 200 && !"STOP".equals(h.body().get("disposition"))) {
                        gaps.add(t - last); if (t - last > leaseNs) inc("renewal_gap_over_lease"); last = t; inc("renewals");
                    } else { inc("heartbeat_rejected_" + h.status() + "_" + h.body().get("code")); lost = true; break; }
                    next = Math.max(next + every, t);
                }
                if (lost) { inc("attempts_abandoned"); continue; }
                byte[] bytes = ("" + delay).getBytes();
                String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), key = prefix + "value";
                int u = upload(key, bytes, sha);
                if (u / 100 != 2) { inc("upload_status_" + u); continue; }
                var art = Map.of("key", key, "length", bytes.length, "sha256", sha, "media_type", "application/json");
                var rep = call("POST", sched + "/v1/attempts/report", Map.of("identity", id, "outcome", "SUCCESS", "outputs", Map.of("value", art)), "report");
                long t = System.nanoTime();
                gaps.add(t - last); if (t - last > leaseNs) inc("renewal_gap_over_lease");
                if (rep.status() == 200) { successNs.add(t); if (accepted.incrementAndGet() == total) doneNs = t; }
                else inc("report_rejected_" + rep.status() + "_" + rep.body().get("code"));
            } catch (InterruptedException e) { return; }
            catch (Exception e) { inc("worker_exception_" + e.getClass().getSimpleName()); }
        }
    }

    static void observer(long intervalMs) {
        while (!stop) {
            try { var r = call("GET", sched + "/v1/metrics", null, "metrics"); if (r.status() != 200) inc("metrics_status_" + r.status()); Thread.sleep(intervalMs); }
            catch (InterruptedException e) { return; }
            catch (Exception e) { inc("observer_exception_" + e.getClass().getSimpleName()); }
        }
    }

    static Map<String, Object> stats(List<Long> src, double scale) {
        List<Long> v; synchronized (src) { v = new ArrayList<>(src); }
        Collections.sort(v);
        var m = new LinkedHashMap<String, Object>(); m.put("n", v.size());
        if (v.isEmpty()) return m;
        for (double p : new double[]{0.50, 0.99, 0.999}) m.put("p" + (p == 0.999 ? "99.9" : "" + (int) Math.round(p * 100)), v.get((int) Math.ceil(p * v.size()) - 1) / scale);
        m.put("max", v.get(v.size() - 1) / scale);
        return m;
    }

    public static void main(String[] a) {
        try { run(a); }
        catch (Throwable e) { e.printStackTrace(); System.exit(2); }   // never leave worker threads running without a driver
    }

    static void run(String[] a) throws Exception {
        sched = a[0]; store = a[1];
        int workers = Integer.parseInt(a[2]), observers = Integer.parseInt(a[3]), jobs = Integer.parseInt(a[4]), perJob = Integer.parseInt(a[5]), delay = Integer.parseInt(a[6]);
        long obsMs = Long.parseLong(a[7]), maxSeconds = Long.parseLong(a[9]); Path out = Path.of(a[8]);
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
        var h = call("GET", sched + "/v1/health", null, "health");
        UUID runId = UUID.fromString((String) h.body().get("scheduler_run_id"));
        long leaseMs = ((Number) h.body().get("lease_timeout_ms")).longValue();
        total = (long) jobs * perJob;
        var threads = new ArrayList<Thread>();
        for (int i = 0; i < workers; i++) threads.add(Thread.ofPlatform().name("w" + i).start(() -> worker(runId, leaseMs)));
        for (int i = 0; i < observers; i++) threads.add(Thread.ofPlatform().name("o" + i).start(() -> observer(obsMs)));
        var jobIds = new ArrayList<UUID>();
        long t0 = System.nanoTime();
        for (int j = 0; j < jobs; j++) {
            UUID jid = UUID.randomUUID(); jobIds.add(jid);
            var tasks = new ArrayList<Object>();
            tasks.add(Map.of("task_id", "t000", "operation", "fixture_write", "parameters", Map.of("value", 1, "delay_ms", delay), "parents", List.of(), "inputs", Map.of(), "outputs", List.of("value")));
            for (int i = 1; i < perJob; i++)
                tasks.add(Map.of("task_id", String.format("t%03d", i), "operation", "fixture_add", "parameters", Map.of("amount", 1, "delay_ms", delay),
                    "parents", List.of("t000"), "inputs", Map.of("value", Map.of("task_id", "t000", "output_name", "value")), "outputs", List.of("value")));
            var manifest = Map.of("schema_version", 1, "job_id", jid, "tasks", tasks, "final_outputs", Map.of("out", Map.of("task_id", "t001", "output_name", "value")));
            Resp r = null;
            for (int attempt = 0; attempt < 200; attempt++) {   // 503 OVERLOADED is load shedding: retry like a real client
                r = call("POST", sched + "/v1/jobs", Map.of("scheduler_run_id", runId, "manifest", manifest), "submit");
                if (r.status() != 503) break;
                inc("submit_retried_503"); Thread.sleep(20);
            }
            if (r.status() / 100 != 2) throw new IllegalStateException("submit " + r.status() + " " + r.body());
        }
        long submittedNs = System.nanoTime();
        while (doneNs == 0 && System.nanoTime() - t0 < maxSeconds * 1_000_000_000L) Thread.sleep(200);
        stop = true;
        for (var t : threads) t.join(15_000);
        // Scheduler-side view: job states and durations from snapshots, then the final metrics.
        var jobDur = new ArrayList<Long>(); var states = new TreeMap<String, Integer>();
        for (UUID jid : jobIds) {
            var s = call("GET", sched + "/v1/jobs/" + jid, null, "snapshot").body();
            states.merge(String.valueOf(s.get("state")), 1, Integer::sum);
            if (s.get("completed_elapsed_ns") instanceof Number c && s.get("accepted_elapsed_ns") instanceof Number acc) jobDur.add(c.longValue() - acc.longValue());
        }
        var metrics = call("GET", sched + "/v1/metrics", null, "final_metrics").body();
        List<Long> succ; synchronized (successNs) { succ = new ArrayList<>(successNs); }
        Collections.sort(succ);
        long stall = 0; for (int i = 1; i < succ.size(); i++) stall = Math.max(stall, succ.get(i) - succ.get(i - 1));
        var res = new LinkedHashMap<String, Object>();
        res.put("config", Map.of("workers", workers, "observers", observers, "observer_interval_ms", obsMs, "jobs", jobs, "tasks_per_job", perJob,
            "tasks", total, "task_delay_ms", delay, "lease_ms", leaseMs, "heartbeat_every_ms", Math.max(1, leaseMs / 5)));
        long end = doneNs == 0 ? System.nanoTime() : doneNs;
        res.put("progress", Map.of("accepted_successes", accepted.get(), "completed", doneNs != 0, "submit_s", (submittedNs - t0) / 1e9,
            "wall_s", (end - t0) / 1e9, "tasks_per_s", accepted.get() / ((end - t0) / 1e9), "longest_gap_between_successes_ms", stall / 1e6,
            "ideal_wall_s", Math.ceil((double) (total - jobs) / workers) * delay / 1000.0 + delay / 1000.0));
        res.put("job_states", states);
        res.put("job_duration_s", stats(jobDur, 1e9));
        res.put("renewal_gap_ms", stats(gaps, 1e6));
        var r = new TreeMap<String, Object>(); for (var e : rtt.entrySet()) r.put(e.getKey(), stats(e.getValue(), 1e6));
        res.put("round_trip_ms", r);
        var cs = new TreeMap<String, Long>(); counts.forEach((k, v) -> cs.put(k, v.get()));
        res.put("client_counts", cs);
        res.put("scheduler_counters", metrics.get("counters"));
        res.put("scheduler_tasks_by_state", metrics.get("tasks_by_state"));
        Files.write(out, M.writerWithDefaultPrettyPrinter().writeValueAsBytes(res));
        System.out.println(M.writerWithDefaultPrettyPrinter().writeValueAsString(res));
        System.exit(0);
    }
}
