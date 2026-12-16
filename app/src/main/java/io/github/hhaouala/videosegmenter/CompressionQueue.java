package io.github.hhaouala.videosegmenter;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class CompressionQueue {
    private static final int PARALLEL = 2;
    private static CompressionQueue instance;

    enum State { QUEUED, RUNNING, PAUSED, COMPLETE, FAILED, CANCELLED }

    record View(String id, String name, File original, VideoEngine.CompressionProfile profile,
                State state, int percent, long estimateBytes, long estimateMillis,
                File result, long resultBytes, boolean saved, String error) {
        boolean hasResult() { return state == State.COMPLETE && result != null; }
    }

    private static final class Job {
        String id, name, error = "";
        File original, result;
        VideoEngine.CompressionProfile profile;
        State state = State.QUEUED;
        int percent;
        long estimateBytes, estimateMillis, resultBytes;
        boolean saved;
        VideoEngine engine;

        View view() {
            return new View(id, name, original, profile, state, percent, estimateBytes, estimateMillis,
                    result, resultBytes, saved, error);
        }
    }

    private final File storage;
    private final String binaries;
    private final SharedPreferences preferences;
    private final LinkedHashMap<String, Job> jobs = new LinkedHashMap<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();

    static synchronized CompressionQueue get(Context context) {
        if (instance == null) instance = new CompressionQueue(context.getApplicationContext());
        return instance;
    }

    private CompressionQueue(Context context) {
        storage = new File(context.getFilesDir(), "compressions");
        binaries = context.getApplicationInfo().nativeLibraryDir;
        preferences = context.getSharedPreferences("compression-queue", Context.MODE_PRIVATE);
        try {
            JSONArray data = new JSONArray(preferences.getString("jobs", "[]"));
            for (int i = 0; i < data.length(); i++) restore(data.getJSONObject(i));
            persist();
        } catch (JSONException error) {
            android.util.Log.e("CompressionQueue", "Lecture des tâches impossible", error);
        }
    }

    File storage() { return storage; }

    private void restore(JSONObject data) throws JSONException {
        Job job = new Job();
        job.id = data.getString("id");
        job.name = data.getString("name");
        job.original = new File(data.getString("original"));
        job.profile = VideoEngine.CompressionProfile.valueOf(data.getString("profile"));
        job.state = State.valueOf(data.getString("state"));
        job.percent = data.optInt("percent");
        if (job.state == State.RUNNING || job.state == State.QUEUED) {
            job.state = State.PAUSED;
            job.percent = 0;
            job.error = "Le traitement redémarrera à la reprise.";
        } else {
            job.error = data.optString("error");
        }
        job.estimateBytes = data.optLong("estimateBytes");
        job.estimateMillis = data.optLong("estimateMillis");
        String result = data.optString("result");
        job.result = result.isEmpty() ? null : new File(result);
        job.resultBytes = data.optLong("resultBytes");
        job.saved = data.optBoolean("saved");
        jobs.put(job.id, job);
    }

    private void persist() {
        JSONArray data = new JSONArray();
        try {
            for (Job job : jobs.values()) {
                data.put(new JSONObject().put("id", job.id).put("name", job.name)
                        .put("original", job.original.getAbsolutePath()).put("profile", job.profile.name())
                        .put("state", job.state.name()).put("percent", job.percent)
                        .put("estimateBytes", job.estimateBytes).put("estimateMillis", job.estimateMillis)
                        .put("result", job.result == null ? "" : job.result.getAbsolutePath())
                        .put("resultBytes", job.resultBytes).put("saved", job.saved).put("error", job.error));
            }
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
        preferences.edit().putString("jobs", data.toString()).apply();
    }

    synchronized String add(VideoEngine.Source source, VideoEngine.CompressionEstimate estimate) {
        Job job = new Job();
        job.id = UUID.randomUUID().toString();
        job.original = source.file();
        job.name = source.name();
        job.profile = estimate.profile();
        job.estimateBytes = estimate.bytes();
        job.estimateMillis = estimate.milliseconds();
        jobs.put(job.id, job);
        persist();
        return job.id;
    }

    synchronized List<View> list() {
        ArrayList<View> views = new ArrayList<>();
        for (Job job : jobs.values()) views.add(job.view());
        return views;
    }

    synchronized void pause(String id) {
        Job job = jobs.get(id);
        if (job == null || (job.state != State.RUNNING && job.state != State.QUEUED)) return;
        if (job.engine != null) job.engine.setPaused(true);
        job.state = State.PAUSED;
        persist();
    }

    synchronized void resume(String id) {
        Job job = jobs.get(id);
        if (job == null || job.state != State.PAUSED) return;
        job.state = State.QUEUED;
        job.error = "";
        persist();
    }

    synchronized void cancel(String id) {
        Job job = jobs.get(id);
        if (job == null || (job.state != State.RUNNING && job.state != State.QUEUED && job.state != State.PAUSED)) return;
        if (job.engine != null) job.engine.cancel();
        job.state = State.CANCELLED;
        persist();
    }

    synchronized void saved(String id) {
        Job job = jobs.get(id);
        if (job == null) return;
        job.saved = true;
        persist();
    }

    synchronized boolean forget(String id) {
        Job job = jobs.get(id);
        if (job == null || job.engine != null) return false;
        if (job.state != State.COMPLETE && job.state != State.CANCELLED && job.state != State.FAILED) return false;
        MainActivity.deleteTree(job.original.getParentFile());
        jobs.remove(id);
        persist();
        return true;
    }

    synchronized int schedule() {
        int running = 0;
        for (Job job : jobs.values()) if (job.state == State.RUNNING) running++;
        for (Job job : jobs.values()) {
            if (running == PARALLEL) break;
            if (job.state != State.QUEUED) continue;
            job.state = State.RUNNING;
            running++;
            if (job.engine == null) {
                job.engine = new VideoEngine(binaries, CompressionQueue::signal);
                workers.execute(() -> run(job));
            } else {
                job.engine.setPaused(false);
            }
            persist();
        }
        return running;
    }

    private static void signal(long pid, boolean pause) {
        try {
            Os.kill(Math.toIntExact(pid), pause ? OsConstants.SIGSTOP : OsConstants.SIGCONT);
        } catch (ErrnoException error) {
            if (error.errno != OsConstants.ESRCH) throw new IllegalStateException(error);
        }
    }

    private void run(Job job) {
        VideoEngine engine = job.engine;
        VideoEngine.Compression output = null;
        Exception failure = null;
        File outputFolder = new File(job.original.getParentFile(), "output");
        try {
            MainActivity.deleteTree(outputFolder);
            java.nio.file.Files.createDirectories(outputFolder.toPath());
            VideoEngine.Source source = engine.probe(job.original, job.name);
            output = engine.compressLosslessly(source, outputFolder, job.profile, percent -> {
                synchronized (this) { job.percent = Math.max(job.percent, percent); }
            });
        } catch (Exception error) {
            failure = error;
        }
        synchronized (this) {
            job.engine = null;
            if (job.state == State.CANCELLED || (job.state == State.PAUSED && failure != null)) {
                MainActivity.deleteTree(outputFolder);
            } else if (failure != null) {
                job.state = State.FAILED;
                job.error = failure.getMessage() == null ? "Compression interrompue." : failure.getMessage();
                MainActivity.deleteTree(outputFolder);
            } else {
                job.state = State.COMPLETE;
                job.percent = 100;
                job.result = output.file();
                job.resultBytes = output.resultBytes();
                if (!output.savedSpace()) MainActivity.deleteTree(outputFolder);
            }
            persist();
        }
    }

    synchronized void suspend() {
        for (Job job : jobs.values()) {
            if (job.state == State.RUNNING || job.state == State.QUEUED) {
                if (job.engine != null) job.engine.setPaused(true);
                job.state = State.PAUSED;
            }
        }
        persist();
    }
}
