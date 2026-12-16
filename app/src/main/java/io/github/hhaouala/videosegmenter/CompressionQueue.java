package io.github.hhaouala.videosegmenter;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.HexFormat;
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

    record MergeSource(Uri uri, String digest) {}

    record View(String id, String name, File original, VideoEngine.CompressionProfile profile,
                State state, int percent, long estimateBytes, long estimateMillis,
                File result, long resultBytes, boolean saved, String error,
                boolean isMerge, List<MergeSource> mergeSources, Uri exportUri, String exportDigest, String operationId, boolean exportOnly, boolean lossy) {
        String profileLabel() { return profile.label(lossy); }
    }

    private static final class Job {
        String id, name, error = "", operationId = "";
        File original, result;
        VideoEngine.CompressionProfile profile;
        State state = State.QUEUED;
        int percent;
        long estimateBytes, estimateMillis, resultBytes;
        boolean saved, merge, exportOnly, lossy;
        List<MergeSource> mergeSources = List.of();
        Uri exportUri;
        String exportDigest = "";
        VideoEngine engine;

        boolean isMerge() { return merge; }

        View view() {
            return new View(id, name, original, profile, state, percent, estimateBytes, estimateMillis,
                    result, resultBytes, saved, error, merge, mergeSources, exportUri, exportDigest, operationId, exportOnly, lossy);
        }
    }

    private final File storage;
    private final String binaries;
    private final ContentResolver resolver;
    private final SharedPreferences preferences;
    private final LinkedHashMap<String, Job> jobs = new LinkedHashMap<>();
    private final LinkedHashMap<String, List<Uri>> operationSources = new LinkedHashMap<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();

    static synchronized CompressionQueue get(Context context) {
        if (instance == null) instance = new CompressionQueue(context.getApplicationContext());
        return instance;
    }

    private CompressionQueue(Context context) {
        storage = new File(context.getFilesDir(), "compressions");
        binaries = context.getApplicationInfo().nativeLibraryDir;
        resolver = context.getContentResolver();
        preferences = context.getSharedPreferences("compression-queue", Context.MODE_PRIVATE);
        try {
            JSONObject holds = new JSONObject(preferences.getString("operationSources", "{}"));
            for (var keys = holds.keys(); keys.hasNext();) {
                String id = keys.next();
                JSONArray refs = holds.getJSONArray(id);
                var uris = new ArrayList<Uri>();
                for (int i = 0; i < refs.length(); i++) uris.add(Uri.parse(refs.getString(i)));
                operationSources.put(id, List.copyOf(uris));
            }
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
        job.operationId = data.optString("operationId");
        job.exportOnly = data.optBoolean("exportOnly");
        job.lossy = data.optBoolean("lossy");
        job.original = new File(data.getString("original"));
        job.profile = VideoEngine.CompressionProfile.valueOf(data.getString("profile"));
        job.state = State.valueOf(data.getString("state"));
        job.percent = data.optInt("percent");
        job.error = data.optString("error");
        job.estimateBytes = data.optLong("estimateBytes");
        job.estimateMillis = data.optLong("estimateMillis");
        String result = data.optString("result");
        job.result = result.isEmpty() ? null : new File(result);
        job.resultBytes = data.optLong("resultBytes");
        job.saved = data.optBoolean("saved");
        JSONArray sources = data.optJSONArray("mergeSources");
        if (sources != null) {
            ArrayList<MergeSource> refs = new ArrayList<>();
            for (int i = 0; i < sources.length(); i++) {
                JSONObject ref = sources.getJSONObject(i);
                refs.add(new MergeSource(Uri.parse(ref.getString("uri")), ref.getString("digest")));
            }
            job.mergeSources = List.copyOf(refs);
        }
        job.merge = data.optBoolean("merge", !job.mergeSources.isEmpty());
        String export = data.optString("exportUri");
        job.exportUri = export.isEmpty() ? null : Uri.parse(export);
        job.exportDigest = data.optString("exportDigest");
        if (job.state == State.RUNNING || job.state == State.QUEUED || job.state == State.PAUSED) {
            if (job.exportUri != null && !job.exportDigest.isEmpty() && VideoDownloads.pending(resolver, job.exportUri) == 0) {
                job.state = State.COMPLETE;
                job.percent = 100;
                job.error = "";
                job.saved = true;
            } else {
                job.state = State.PAUSED;
                job.percent = job.isMerge() && job.result != null && job.result.isFile() ? 95 : 0;
                job.error = job.percent == 95 ? "L’enregistrement reprendra." : "Le traitement redémarrera à la reprise.";
            }
        }
        jobs.put(job.id, job);
    }

    private void persist() { persist(false); }

    private void persist(boolean synchronous) {
        JSONArray data = new JSONArray();
        JSONObject holds = new JSONObject();
        try {
            for (var entry : operationSources.entrySet()) {
                JSONArray refs = new JSONArray();
                for (Uri uri : entry.getValue()) refs.put(uri.toString());
                holds.put(entry.getKey(), refs);
            }
            for (Job job : jobs.values()) {
                JSONArray sources = new JSONArray();
                for (MergeSource source : job.mergeSources) {
                    sources.put(new JSONObject().put("uri", source.uri.toString()).put("digest", source.digest));
                }
                data.put(new JSONObject().put("id", job.id).put("name", job.name)
                        .put("original", job.original.getAbsolutePath()).put("profile", job.profile.name()).put("operationId", job.operationId).put("exportOnly", job.exportOnly).put("lossy", job.lossy)
                        .put("state", job.state.name()).put("percent", job.percent)
                        .put("estimateBytes", job.estimateBytes).put("estimateMillis", job.estimateMillis)
                        .put("result", job.result == null ? "" : job.result.getAbsolutePath())
                        .put("resultBytes", job.resultBytes).put("saved", job.saved).put("error", job.error)
                        .put("merge", job.merge).put("mergeSources", sources).put("exportDigest", job.exportDigest)
                        .put("exportUri", job.exportUri == null ? "" : job.exportUri.toString()));
            }
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
        SharedPreferences.Editor editor = preferences.edit().putString("jobs", data.toString())
                .putString("operationSources", holds.toString());
        if (!synchronous) editor.apply();
        else if (!editor.commit()) throw new IllegalStateException("Impossible de mémoriser la destination de la fusion.");
    }

    synchronized String add(VideoEngine.Source source, VideoEngine.CompressionEstimate estimate) {
        return addOperation("", source.name(), source.file(), estimate, List.of());
    }

    synchronized String addOperation(String operationId, String name, File original,
                                     VideoEngine.CompressionEstimate estimate, List<MergeSource> sources) {
        if (!operationId.isEmpty()) {
            for (Job existing : jobs.values()) if (existing.operationId.equals(operationId)) return existing.id;
        }
        Job job = new Job();
        job.id = UUID.randomUUID().toString();
        job.original = original;
        job.name = name;
        job.operationId = operationId;
        job.exportOnly = estimate == null;
        job.lossy = !job.exportOnly && estimate.lossy();
        job.profile = job.exportOnly ? VideoEngine.CompressionProfile.NORMAL : estimate.profile();
        job.estimateBytes = job.exportOnly ? original.length() : estimate.bytes();
        job.estimateMillis = job.exportOnly ? 0 : estimate.milliseconds();
        job.mergeSources = List.copyOf(sources);
        job.merge = !sources.isEmpty();
        if (operationId.isEmpty()) for (MergeSource ref : sources) retainSource(ref.uri);
        jobs.put(job.id, job);
        persist();
        return job.id;
    }

    void retainOperation(String id, List<Uri> uris) {
        synchronized (this) {
            if (operationSources.containsKey(id)) return;
        }
        for (Uri uri : uris) retainSource(uri);
        synchronized (this) {
            operationSources.put(id, List.copyOf(uris));
            persist();
        }
    }

    void releaseOperation(String id) {
        List<Uri> uris;
        synchronized (this) {
            uris = operationSources.remove(id);
            if (uris == null) return;
            persist();
        }
        for (Uri uri : uris) releaseSource(uri);
    }

    private void retainSource(Uri uri) {
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException readOnly) {
            try { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch (SecurityException unavailable) {
                // Some providers only grant the current activity access.
            }
        }
    }

    private void releaseSource(Uri uri) {
        synchronized (this) {
            if (operationSources.values().stream().anyMatch(uris -> uris.contains(uri))
                    || jobs.values().stream().flatMap(job -> job.mergeSources.stream()).anyMatch(ref -> ref.uri.equals(uri))) return;
        }
        for (android.content.UriPermission permission : resolver.getPersistedUriPermissions()) {
            if (!permission.getUri().equals(uri)) continue;
            int mode = (permission.isReadPermission() ? Intent.FLAG_GRANT_READ_URI_PERMISSION : 0)
                    | (permission.isWritePermission() ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
            try { resolver.releasePersistableUriPermission(uri, mode); }
            catch (SecurityException unavailable) {
                // The provider may already have removed the document and its grant.
            }
        }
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
        if (job.engine == null) discardPending(job);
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
        if (job.state != State.COMPLETE) discardPending(job);
        if (job.operationId.isEmpty()) MainActivity.deleteTree(job.original.getParentFile());
        else MainActivity.deleteTree(new File(job.original.getParentFile(), "output"));
        jobs.remove(id);
        persist();
        if (job.operationId.isEmpty()) {
            for (MergeSource ref : job.mergeSources) releaseSource(ref.uri);
        }
        return true;
    }

    synchronized View find(String id) {
        Job job = jobs.get(id);
        return job == null ? null : job.view();
    }

    synchronized void updateMergeSources(String id, List<MergeSource> remaining) {
        Job job = jobs.get(id);
        if (job == null || !job.isMerge()) return;
        List<MergeSource> previous = job.mergeSources;
        job.mergeSources = List.copyOf(remaining);
        persist();
        for (MergeSource ref : previous) {
            if (!remaining.contains(ref)) releaseSource(ref.uri);
        }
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

    static void signal(long pid, boolean pause) {
        try {
            Os.kill(Math.toIntExact(pid), pause ? OsConstants.SIGSTOP : OsConstants.SIGCONT);
        } catch (ErrnoException error) {
            if (error.errno != OsConstants.ESRCH) throw new IllegalStateException(error);
        }
    }

    private void run(Job job) {
        VideoEngine engine = job.engine;
        File outputFolder = new File(job.original.getParentFile(), "output");
        try {
            if (job.exportOnly) {
                synchronized (this) {
                    engine.checkCancelled();
                    job.result = job.original;
                    job.resultBytes = job.original.length();
                    job.percent = 95;
                }
            } else if (job.result == null || !job.result.isFile()) {
                MainActivity.deleteTree(outputFolder);
                java.nio.file.Files.createDirectories(outputFolder.toPath());
                VideoEngine.Source source = engine.probe(job.original, job.name);
                java.util.function.IntConsumer progress = percent -> {
                    synchronized (this) { job.percent = Math.max(job.percent, job.isMerge() ? percent * 95 / 100 : percent); }
                };
                VideoEngine.Compression output = job.lossy
                        ? engine.compressQuality(source, outputFolder, job.profile, progress)
                        : engine.compressLosslessly(source, outputFolder, job.profile, progress);
                synchronized (this) {
                    engine.checkCancelled();
                    job.result = output.file();
                    job.resultBytes = output.resultBytes();
                }
                if (!output.savedSpace()) MainActivity.deleteTree(outputFolder);
            }
            if (job.isMerge()) exportMerge(job, engine);
            else {
                synchronized (this) {
                    engine.checkCancelled();
                    complete(job);
                }
            }
        } catch (Exception failure) {
            synchronized (this) {
                if (job.state != State.CANCELLED) {
                    job.state = State.FAILED;
                    job.error = failure.getMessage() == null ? "Compression interrompue." : failure.getMessage();
                }
                discardPending(job);
                job.result = null;
                MainActivity.deleteTree(outputFolder);
                persist();
            }
        } finally {
            synchronized (this) { job.engine = null; }
        }
    }

    private void discardPending(Job job) {
        if (job.exportUri == null) return;
        try {
            if (VideoDownloads.pending(resolver, job.exportUri) == 1) resolver.delete(job.exportUri, null, null);
        } catch (RuntimeException error) {
            android.util.Log.w("CompressionQueue", "Nettoyage du téléchargement en attente", error);
        }
        job.exportUri = null;
        job.exportDigest = "";
    }

    private void exportMerge(Job job, VideoEngine engine) throws Exception {
        engine.awaitRunning();
        synchronized (this) {
            engine.checkCancelled();
            int state = job.exportUri == null ? -1 : VideoDownloads.pending(resolver, job.exportUri);
            if (state == 0 && !job.exportDigest.isEmpty()) {
                complete(job);
                return;
            }
            if (state != 1) job.exportUri = VideoDownloads.reserve(resolver, job.name, VideoDownloads.DIRECTORY);
            // Keep the pending MediaStore row and compressed file across a stopped process.
            persist(true);
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        VideoDownloads.write(resolver, job.exportUri, job.result, engine, digest);
        for (;;) {
            engine.awaitRunning();
            synchronized (this) {
                engine.checkCancelled();
                if (job.state != State.RUNNING) continue;
                job.exportDigest = HexFormat.of().formatHex(digest.digest());
                persist(true);
                VideoDownloads.publish(resolver, job.exportUri);
                complete(job);
                return;
            }
        }
    }

    private void complete(Job job) {
        job.state = State.COMPLETE;
        job.percent = 100;
        job.error = "";
        if (job.isMerge()) job.saved = true;
        persist();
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
