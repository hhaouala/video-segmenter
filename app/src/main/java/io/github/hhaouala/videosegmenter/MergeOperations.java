package io.github.hhaouala.videosegmenter;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class MergeOperations {
    enum Phase { ASSEMBLY, ESTIMATES }
    enum State { QUEUED, RUNNING, PAUSED, APPROVAL, READY, FAILED, CANCELLED }

    private static final int CAPACITY = 2;
    private static MergeOperations instance;

    record View(String id, int count, String name, Phase phase, State state, int percent, String message,
                List<MergeProcessing.Segment> segments, List<VideoEngine.CompressionEstimate> estimates,
                File merged, List<CompressionQueue.MergeSource> sources, String conversion) {
        boolean assembled() { return merged != null; }
    }

    private static final class Operation {
        String id, name = "Fusion", message = "", conversion = "";
        List<Uri> uris = List.of();
        List<MergeProcessing.Segment> segments = List.of();
        List<CompressionQueue.MergeSource> sources = List.of();
        List<VideoEngine.CompressionEstimate> estimates = List.of();
        File merged;
        Phase phase = Phase.ASSEMBLY;
        State state = State.QUEUED;
        int percent;
        VideoEngine engine;
        MergeProcessing.Prepared prepared;
        boolean approved;

        View view() {
            return new View(id, uris.size(), name, phase, state, percent, message, segments, estimates, merged, sources, conversion);
        }
    }

    private final Context context;
    private final SharedPreferences preferences;
    private final CompressionQueue compressions;
    private final File storage;
    private final LinkedHashMap<String, Operation> operations = new LinkedHashMap<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();

    static synchronized MergeOperations get(Context context) {
        if (instance == null) instance = new MergeOperations(context.getApplicationContext());
        return instance;
    }

    private MergeOperations(Context context) {
        this.context = context;
        compressions = CompressionQueue.get(context);
        preferences = context.getSharedPreferences("merge-operations", Context.MODE_PRIVATE);
        storage = new File(context.getFilesDir(), "merges");
        try {
            JSONArray data = new JSONArray(preferences.getString("operations", "[]"));
            for (int i = 0; i < data.length(); i++) restore(data.getJSONObject(i));
            persist();
        } catch (JSONException | IllegalArgumentException error) {
            android.util.Log.e("MergeOperations", "Lecture des fusions impossible", error);
        }
    }

    private void restore(JSONObject data) throws JSONException {
        Operation job = new Operation();
        job.id = data.getString("id");
        job.name = data.getString("name");
        job.phase = Phase.valueOf(data.getString("phase"));
        job.state = State.valueOf(data.getString("state"));
        job.percent = data.optInt("percent");
        job.message = data.optString("message");
        job.conversion = data.optString("conversion");
        JSONArray inputs = data.getJSONArray("uris");
        ArrayList<Uri> uris = new ArrayList<>();
        for (int i = 0; i < inputs.length(); i++) uris.add(Uri.parse(inputs.getString(i)));
        job.uris = List.copyOf(uris);
        JSONArray order = data.getJSONArray("segments");
        ArrayList<MergeProcessing.Segment> segments = new ArrayList<>();
        for (int i = 0; i < order.length(); i++) {
            JSONObject item = order.getJSONObject(i);
            segments.add(new MergeProcessing.Segment(Uri.parse(item.getString("uri")), item.getString("name"),
                    item.getLong("time"), item.getString("label"), item.getString("batch")));
        }
        job.segments = List.copyOf(segments);
        JSONArray fingerprints = data.getJSONArray("sources");
        ArrayList<CompressionQueue.MergeSource> sources = new ArrayList<>();
        for (int i = 0; i < fingerprints.length(); i++) {
            JSONObject item = fingerprints.getJSONObject(i);
            sources.add(new CompressionQueue.MergeSource(Uri.parse(item.getString("uri")), item.getString("digest")));
        }
        job.sources = List.copyOf(sources);
        JSONArray profiles = data.getJSONArray("estimates");
        ArrayList<VideoEngine.CompressionEstimate> estimates = new ArrayList<>();
        for (int i = 0; i < profiles.length(); i++) {
            JSONObject item = profiles.getJSONObject(i);
            estimates.add(new VideoEngine.CompressionEstimate(VideoEngine.CompressionProfile.valueOf(item.getString("profile")),
                    item.getLong("size"), item.getLong("time"), item.optBoolean("lossy")));
        }
        job.estimates = List.copyOf(estimates);
        String filename = data.optString("merged");
        if (!filename.isEmpty()) job.merged = new File(folder(job), filename);
        if (job.state == State.RUNNING || job.state == State.QUEUED || job.state == State.PAUSED || job.state == State.APPROVAL) {
            job.state = State.PAUSED;
            job.percent = 0;
            job.message = "L’étape en cours redémarrera à la reprise.";
        }
        operations.put(job.id, job);
    }

    private File folder(Operation job) { return new File(storage, job.id); }

    private void persist() {
        JSONArray data = new JSONArray();
        try {
            for (Operation job : operations.values()) {
                JSONArray inputs = new JSONArray();
                for (Uri uri : job.uris) inputs.put(uri.toString());
                JSONArray order = new JSONArray();
                for (var item : job.segments) {
                    order.put(new JSONObject().put("uri", item.uri().toString()).put("name", item.name()).put("time", item.time())
                            .put("label", item.dateLabel()).put("batch", item.batch()));
                }
                JSONArray sources = new JSONArray();
                for (var ref : job.sources) {
                    sources.put(new JSONObject().put("uri", ref.uri().toString()).put("digest", ref.digest()));
                }
                JSONArray profiles = new JSONArray();
                for (var estimate : job.estimates) {
                    profiles.put(new JSONObject().put("profile", estimate.profile().name())
                            .put("size", estimate.bytes()).put("time", estimate.milliseconds()).put("lossy", estimate.lossy()));
                }
                data.put(new JSONObject().put("id", job.id).put("name", job.name).put("phase", job.phase.name())
                        .put("state", job.state.name()).put("percent", job.percent).put("message", job.message)
                        .put("conversion", job.conversion).put("merged", job.merged == null ? "" : job.merged.getName())
                        .put("uris", inputs).put("segments", order).put("sources", sources).put("estimates", profiles));
            }
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
        preferences.edit().putString("operations", data.toString()).apply();
    }

    synchronized String add(List<Uri> uris) {
        Operation job = new Operation();
        job.id = UUID.randomUUID().toString();
        job.uris = List.copyOf(uris);
        operations.put(job.id, job);
        persist();
        return job.id;
    }

    synchronized List<View> list() {
        ArrayList<View> views = new ArrayList<>();
        for (Operation job : operations.values()) views.add(job.view());
        return views;
    }

    synchronized void pause(String id) {
        Operation job = operations.get(id);
        if (job == null || (job.state != State.RUNNING && job.state != State.QUEUED)) return;
        if (job.engine != null) job.engine.setPaused(true);
        job.state = State.PAUSED;
        persist();
    }

    synchronized void resume(String id) {
        Operation job = operations.get(id);
        if (job == null || (job.state != State.PAUSED && job.state != State.FAILED && job.state != State.CANCELLED)) return;
        if (job.engine != null && job.state != State.PAUSED) return;
        job.state = State.QUEUED;
        if (job.engine == null && job.prepared == null) job.percent = 0;
        job.message = "";
        persist();
    }

    synchronized void approve(String id) {
        Operation job = operations.get(id);
        if (job == null || job.state != State.APPROVAL) return;
        job.approved = true;
        job.state = State.QUEUED;
        persist();
    }

    synchronized void cancel(String id) {
        Operation job = operations.get(id);
        if (job == null || job.state == State.READY || job.state == State.FAILED || job.state == State.CANCELLED) return;
        if (job.engine != null) job.engine.cancel();
        else clearAssembly(job);
        job.state = State.CANCELLED;
        job.message = "";
        persist();
    }

    synchronized boolean forget(String id) {
        Operation job = operations.get(id);
        if (job == null || job.engine != null || job.state == State.QUEUED
                || job.state == State.RUNNING || job.state == State.PAUSED || job.state == State.APPROVAL) return false;
        operations.remove(id);
        persist();
        workers.execute(() -> {
            compressions.releaseOperation(id);
            MainActivity.deleteTree(folder(job));
        });
        return true;
    }

    synchronized int schedule() {
        int running = 0;
        for (Operation job : operations.values()) if (job.state == State.RUNNING) running++;
        for (Operation job : operations.values()) {
            if (running == CAPACITY) break;
            if (job.state != State.QUEUED) continue;
            job.state = State.RUNNING;
            running++;
            if (job.engine == null) {
                job.engine = new VideoEngine(context.getApplicationInfo().nativeLibraryDir, CompressionQueue::signal);
                workers.execute(() -> run(job));
            } else {
                job.engine.setPaused(false);
            }
            persist();
        }
        return running;
    }

    synchronized void suspend() {
        for (Operation job : operations.values()) {
            if (job.state != State.RUNNING && job.state != State.QUEUED) continue;
            if (job.engine != null) job.engine.setPaused(true);
            job.state = State.PAUSED;
        }
        persist();
    }

    private void run(Operation job) {
        VideoEngine engine = job.engine;
        try {
            if (job.phase == Phase.ASSEMBLY) assemble(job, engine);
            else estimate(job, engine);
        } catch (Exception error) {
            clearAssembly(job);
            synchronized (this) {
                if (job.state != State.CANCELLED) {
                    job.state = State.FAILED;
                    job.message = error.getMessage() == null ? "Fusion interrompue." : error.getMessage();
                }
                job.engine = null;
                persist();
            }
        }
    }

    private void assemble(Operation job, VideoEngine engine) throws Exception {
        compressions.retainOperation(job.id, job.uris);
        MergeProcessing processor = new MergeProcessing(context, engine);
        MergeProcessing.Prepared prepared = job.prepared;
        if (prepared == null) {
            File scratch = new File(folder(job), "assembly");
            MainActivity.deleteTree(scratch);
            Files.createDirectories(scratch.toPath());
            report(job, "Lecture des dates et du nombre de pistes…", 0);
            List<MergeProcessing.Segment> ordered = processor.readSegments(job.uris);
            synchronized (this) {
                job.segments = ordered;
                job.name = ordered.get(0).name();
                persist();
            }
            prepared = processor.prepare(scratch, ordered, (message, percent) -> report(job, message, percent));
        }
        MergeProcessing.Prepared plan = prepared;
        if (plan.plan().conversionCount() > 0 && !job.approved) {
            transition(job, engine, () -> {
                job.prepared = plan;
                job.conversion = conversion(plan.plan());
                job.state = State.APPROVAL;
                job.message = "Conversion à confirmer";
            });
            return;
        }
        synchronized (this) { job.conversion = conversion(plan.plan()); }
        VideoEngine.Source merged = processor.assemble(plan, folder(job), (message, percent) -> report(job, message, percent));
        transition(job, engine, () -> {
            job.name = merged.name();
            job.merged = merged.file();
            job.sources = plan.sources();
            job.prepared = null;
            job.phase = Phase.ESTIMATES;
            job.state = State.QUEUED;
            job.percent = 0;
            job.message = "";
        });
    }

    private static String conversion(MergePlanner.Plan plan) {
        return plan.videoConversions() + " vidéo(s) à réencoder · " + plan.audioOnlyConversions()
                + " audio(s) à adapter · " + (plan.parts().size() - plan.conversionCount()) + " segment(s) à copier · "
                + plan.extension();
    }

    private void estimate(Operation job, VideoEngine engine) throws Exception {
        File scratch = new File(folder(job), "estimates");
        MainActivity.deleteTree(scratch);
        Files.createDirectories(scratch.toPath());
        List<VideoEngine.CompressionEstimate> estimates;
        try {
            report(job, "Mesure sur la vidéo fusionnée…", 0);
            VideoEngine.Source merged = engine.probe(job.merged, job.name);
            estimates = engine.estimateQuality(merged, scratch,
                    percent -> report(job, "Mesure sur la vidéo fusionnée…", percent));
        } finally {
            MainActivity.deleteTree(scratch);
        }
        transition(job, engine, () -> {
            job.estimates = List.copyOf(estimates);
            job.state = State.READY;
            job.percent = 100;
            job.message = "";
        });
    }

    private void transition(Operation job, VideoEngine engine, Runnable update) throws Exception {
        for (;;) {
            engine.awaitRunning();
            synchronized (this) {
                engine.checkCancelled();
                if (job.state != State.RUNNING) continue;
                update.run();
                job.engine = null;
                persist();
                return;
            }
        }
    }

    private synchronized void report(Operation job, String message, int percent) {
        if (job.state != State.RUNNING) return;
        job.message = message;
        job.percent = Math.max(job.percent, percent);
    }

    private void clearAssembly(Operation job) {
        MainActivity.deleteTree(new File(folder(job), "assembly"));
        job.prepared = null;
        job.approved = false;
    }
}
