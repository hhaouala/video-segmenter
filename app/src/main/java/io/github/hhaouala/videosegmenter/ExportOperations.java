package io.github.hhaouala.videosegmenter;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class ExportOperations {
    enum State { QUEUED, RUNNING, PAUSED, REVIEW, COMPLETE, INCOMPATIBLE, FAILED, CANCELLED }

    record Output(String name, Uri uri, long duration) {}
    record View(String id, String name, ExportCuts.Mode mode, boolean separate, boolean canEncode, boolean render,
                State state, int percent, String message, List<VideoEngine.Range> requested,
                List<VideoEngine.Range> planned, List<Output> outputs, String path, File source, long duration,
                List<Integer> clipIds, List<ExportCuts.Suggestions> suggestions) {}

    private static ExportOperations instance;

    private static final class Job {
        String id, name, path, message = "";
        File source;
        ExportCuts.Mode mode;
        boolean separate, canEncode, render, staged;
        State state = State.QUEUED;
        int percent;
        long duration;
        List<Integer> clipIds = List.of();
        List<VideoEngine.Range> requested, planned = List.of();
        List<ExportCuts.Suggestions> suggestions = List.of();
        final ArrayList<Output> outputs = new ArrayList<>();
        VideoEngine engine;
        VideoEngine.Timeline timeline;

        View view() {
            return new View(id, name, mode, separate, canEncode, render, state, percent, message,
                    requested, planned, List.copyOf(outputs), path, source, duration, clipIds, suggestions);
        }

        boolean needsSource() {
            return state != State.COMPLETE && state != State.CANCELLED;
        }
    }

    private final Context context;
    private final ContentResolver resolver;
    private final SharedPreferences preferences;
    private final File work;
    private final LinkedHashMap<String, Job> jobs = new LinkedHashMap<>();
    private final LinkedHashSet<File> retired = new LinkedHashSet<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();

    static synchronized ExportOperations get(Context context) {
        if (instance == null) instance = new ExportOperations(context.getApplicationContext());
        return instance;
    }

    private ExportOperations(Context context) {
        this.context = context;
        resolver = context.getContentResolver();
        preferences = context.getSharedPreferences("export-operations", Context.MODE_PRIVATE);
        work = new File(context.getFilesDir(), "exports");
        try {
            JSONArray data = new JSONArray(preferences.getString("jobs", "[]"));
            for (int i = 0; i < data.length(); i++) restore(data.getJSONObject(i));
            JSONArray releases = new JSONArray(preferences.getString("retired", "[]"));
            for (int i = 0; i < releases.length(); i++) retired.add(new File(releases.getString(i)));
            reap();
            for (Job job : jobs.values()) {
                if (job.state == State.CANCELLED && !job.outputs.isEmpty()) workers.execute(() -> discard(job));
            }
        } catch (JSONException | IllegalArgumentException error) {
            android.util.Log.e("ExportOperations", "Lecture des exports impossible", error);
        }
    }

    private void restore(JSONObject item) throws JSONException {
        if (!item.getBoolean("render") && item.getJSONArray("outputs").length() == 0) return;
        Job job = new Job();
        job.id = item.getString("id");
        job.name = item.getString("name");
        job.path = item.getString("path");
        job.source = new File(item.getString("source"));
        job.duration = item.optLong("duration");
        JSONArray ids = item.optJSONArray("clipIds");
        if (ids != null) {
            ArrayList<Integer> clips = new ArrayList<>(ids.length());
            for (int i = 0; i < ids.length(); i++) clips.add(ids.getInt(i));
            job.clipIds = List.copyOf(clips);
        }
        job.mode = ExportCuts.Mode.valueOf(item.getString("mode"));
        job.requested = readRanges(item.getJSONArray("requested"));
        job.planned = readRanges(item.getJSONArray("planned"));
        job.separate = item.getBoolean("separate");
        job.canEncode = item.getBoolean("canEncode");
        job.render = item.getBoolean("render");
        job.staged = item.getBoolean("staged");
        job.state = State.valueOf(item.getString("state"));
        job.message = item.optString("message");
        job.percent = item.optInt("percent");
        JSONArray outputs = item.getJSONArray("outputs");
        for (int i = 0; i < outputs.length(); i++) {
            JSONObject output = outputs.getJSONObject(i);
            job.outputs.add(new Output(output.getString("name"), Uri.parse(output.getString("uri")), output.getLong("duration")));
        }
        if (job.state == State.RUNNING || job.state == State.QUEUED || job.state == State.PAUSED) {
            job.state = State.PAUSED;
            job.percent = job.staged ? 96 : 0;
            job.message = job.staged ? "La publication reprendra." : "L’étape en cours redémarrera à la reprise.";
        }
        jobs.put(job.id, job);
    }

    private static List<VideoEngine.Range> readRanges(JSONArray array) throws JSONException {
        ArrayList<VideoEngine.Range> ranges = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONArray pair = array.getJSONArray(i);
            ranges.add(new VideoEngine.Range(pair.getLong(0), pair.getLong(1)));
        }
        return List.copyOf(ranges);
    }

    private static JSONArray writeRanges(List<VideoEngine.Range> ranges) {
        JSONArray array = new JSONArray();
        for (VideoEngine.Range range : ranges) array.put(new JSONArray().put(range.start()).put(range.end()));
        return array;
    }

    private void persist(boolean durable) {
        JSONArray array = new JSONArray();
        JSONArray releases = new JSONArray();
        try {
            for (Job job : jobs.values()) {
                if (!job.render && job.outputs.isEmpty()) continue;
                JSONArray outputs = new JSONArray();
                for (Output output : job.outputs) {
                    outputs.put(new JSONObject().put("name", output.name).put("uri", output.uri.toString())
                            .put("duration", output.duration));
                }
                array.put(new JSONObject().put("id", job.id).put("name", job.name).put("path", job.path)
                        .put("source", job.source.getAbsolutePath()).put("mode", job.mode.name())
                        .put("duration", job.duration).put("clipIds", new JSONArray(job.clipIds))
                        .put("requested", writeRanges(job.requested)).put("planned", writeRanges(job.planned))
                        .put("separate", job.separate).put("canEncode", job.canEncode).put("render", job.render)
                        .put("staged", job.staged).put("state", job.state.name()).put("message", job.message)
                        .put("percent", job.percent).put("outputs", outputs));
            }
            for (File file : retired) releases.put(file.getAbsolutePath());
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
        SharedPreferences.Editor editor = preferences.edit().putString("jobs", array.toString()).putString("retired", releases.toString());
        if (!durable) editor.apply();
        else if (!editor.commit()) throw new IllegalStateException("Impossible de mémoriser les fichiers de l’export.");
    }

    synchronized String add(VideoEngine.Source source, List<Integer> clipIds, List<VideoEngine.Range> requested,
                            ExportCuts.Mode mode, boolean separate) {
        Job job = new Job();
        job.id = UUID.randomUUID().toString();
        job.source = source.file();
        job.duration = source.duration();
        job.clipIds = List.copyOf(clipIds);
        job.name = source.name();
        job.path = separate ? SegmentExports.ROOT + SegmentExports.newBatch() : VideoDownloads.DIRECTORY;
        job.requested = List.copyOf(requested);
        job.mode = mode;
        job.canEncode = source.canBeExact();
        job.separate = separate;
        jobs.put(job.id, job);
        return job.id;
    }

    synchronized List<View> list() {
        ArrayList<View> latest = new ArrayList<>();
        for (Job job : jobs.values()) latest.add(job.view());
        java.util.Collections.reverse(latest);
        return latest;
    }

    synchronized void retire(File source) {
        retired.add(source);
        reap();
    }

    private void reap() {
        var iterator = retired.iterator();
        while (iterator.hasNext()) {
            File source = iterator.next();
            if (jobs.values().stream().anyMatch(job -> job.source.equals(source) && (job.needsSource() || job.engine != null))) continue;
            iterator.remove();
            workers.execute(() -> MainActivity.deleteTree(source.getParentFile()));
        }
        persist(false);
    }

    synchronized void approve(String id) {
        Job job = jobs.get(id);
        if (job == null || job.state != State.REVIEW) return;
        job.render = true;
        queue(job);
    }

    synchronized boolean discardReview(String id) {
        Job job = jobs.get(id);
        if (job == null || job.render || !job.outputs.isEmpty()) return false;
        if (job.engine != null) job.engine.cancel();
        job.state = State.CANCELLED;
        jobs.remove(id);
        reap();
        return true;
    }

    synchronized void changeMode(String id, ExportCuts.Mode mode) {
        Job job = jobs.get(id);
        if (job == null || job.engine != null || (job.state != State.INCOMPATIBLE && job.state != State.FAILED)) return;
        job.mode = mode;
        job.render = false;
        job.planned = List.of();
        queue(job);
    }

    synchronized void pause(String id) {
        Job job = jobs.get(id);
        if (job == null || (job.state != State.RUNNING && job.state != State.QUEUED)) return;
        if (job.engine != null) job.engine.setPaused(true);
        job.state = State.PAUSED;
        persist(false);
    }

    synchronized void resume(String id) {
        Job job = jobs.get(id);
        if (job == null) return;
        if (job.state == State.PAUSED || (job.state == State.FAILED && job.engine == null)) queue(job);
    }

    private void queue(Job job) {
        job.state = State.QUEUED;
        job.message = "";
        if (job.engine == null) job.percent = job.staged ? 96 : 0;
        persist(false);
    }

    synchronized void cancel(String id) {
        Job job = jobs.get(id);
        if (job == null || (job.state != State.RUNNING && job.state != State.QUEUED
                && job.state != State.PAUSED && job.state != State.REVIEW)) return;
        if (!job.render) {
            discardReview(id);
            return;
        }
        if (job.engine != null) job.engine.cancel();
        else if (!job.outputs.isEmpty()) workers.execute(() -> discard(job));
        job.state = State.CANCELLED;
        job.timeline = null;
        job.message = "";
        reap();
    }

    synchronized boolean forget(String id) {
        Job job = jobs.get(id);
        if (job == null || job.engine != null || (job.state != State.COMPLETE && job.state != State.CANCELLED
                && job.state != State.FAILED && job.state != State.INCOMPATIBLE)) return false;
        if (job.state != State.COMPLETE && !job.outputs.isEmpty()) return false;
        jobs.remove(id);
        reap();
        return true;
    }

    synchronized void suspend() {
        for (Job job : jobs.values()) {
            if (job.state != State.RUNNING && job.state != State.QUEUED) continue;
            if (job.engine != null) job.engine.setPaused(true);
            job.state = State.PAUSED;
        }
        persist(false);
    }

    synchronized int schedule() {
        for (Job job : jobs.values()) if (job.state == State.RUNNING) return 1;
        for (Job job : jobs.values()) {
            if (job.state != State.QUEUED) continue;
            job.state = State.RUNNING;
            if (job.engine == null) {
                job.engine = new VideoEngine(context.getApplicationInfo().nativeLibraryDir, CompressionQueue::signal);
                workers.execute(() -> run(job));
            } else {
                job.engine.setPaused(false);
            }
            persist(false);
            return 1;
        }
        return 0;
    }

    private void run(Job job) {
        VideoEngine engine = job.engine;
        File folder = new File(work, job.id);
        try {
            if (job.staged) {
                publish(job, engine);
                return;
            }
            if (!job.outputs.isEmpty()) discard(job);
            VideoEngine.Source source = engine.probe(job.source, job.name);
            VideoEngine.Timeline timeline = job.timeline;
            if (timeline == null) {
                report(job, "Recherche des images clés…", 0);
                timeline = engine.index(source, position -> report(job, "Recherche des images clés…",
                        VideoEngine.processPercent(position, source.duration(), 0, job.render ? 5 : 98)));
            }
            if (!job.render) {
                List<ExportCuts.Suggestions> suggestions = ExportCuts.suggest(timeline, job.requested);
                synchronized (this) {
                    job.timeline = timeline;
                    job.suggestions = suggestions;
                    job.duration = source.duration();
                }
                List<VideoEngine.Range> planned = ExportCuts.plan(source, timeline, job.requested, job.mode);
                if (job.mode == ExportCuts.Mode.ENCODE && !job.separate && planned.size() > 32) {
                    throw new IOException("Pour plus de 32 segments, choisissez un fichier par segment ou un export sans réencodage.");
                }
                if (job.separate) VideoEngine.validatePartLengths(planned);
                transition(job, engine, () -> {
                    job.planned = planned;
                    job.state = State.REVIEW;
                    job.percent = 100;
                    job.message = "";
                });
                return;
            }
            MainActivity.deleteTree(folder);
            Files.createDirectories(folder.toPath());
            try {
                render(job, engine, source, timeline, folder);
            } finally {
                MainActivity.deleteTree(folder);
            }
            publish(job, engine);
        } catch (Exception error) {
            discard(job);
            synchronized (this) {
                if (job.state != State.CANCELLED) {
                    job.state = error instanceof ExportCuts.Incompatible ? State.INCOMPATIBLE : State.FAILED;
                    job.message = error.getMessage() == null ? "Export interrompu." : error.getMessage();
                }
                job.engine = null;
                reap();
            }
        }
    }

    private void render(Job job, VideoEngine engine, VideoEngine.Source source, VideoEngine.Timeline timeline, File folder)
            throws Exception {
        String ext = source.extension();
        String base = source.name().substring(0, source.name().length() - ext.length());
        boolean encode = job.mode == ExportCuts.Mode.ENCODE;
        boolean strict = job.mode == ExportCuts.Mode.STRICT;
        int count = job.separate ? job.planned.size() : 1;
        int width = Math.max(3, Integer.toString(count).length());
        VideoEngine.CopyParts parts = encode ? null : engine.splitForCopy(source, timeline, job.planned, folder,
                position -> report(job, "Copie des flux d’origine…", VideoEngine.processPercent(position, source.duration(), 5, 15)));
        List<ExportCuts.Fingerprint> refs = strict ? ExportCuts.reference(engine, source, timeline, job.planned,
                position -> report(job, "Lecture des images d’origine…", VideoEngine.processPercent(position, source.duration(), 20, 23)))
                : List.of();
        int start = strict ? 43 : 20;
        long lastPublication = 0;
        // The system picker may sort by newest first, so insert the last segment first.
        for (int i = count - 1; i >= 0; i--) {
            engine.awaitRunning();
            int number = i + 1;
            List<VideoEngine.Range> ranges = job.separate ? List.of(job.planned.get(i)) : job.planned;
            long duration = ranges.stream().mapToLong(range -> range.end() - range.start()).sum();
            int stepStart = start + (90 - start) * (count - number) / count;
            int stepEnd = start + (90 - start) * (count - i) / count;
            int span = stepEnd - stepStart;
            String label = job.separate ? " · segment " + number + " / " + count : "";
            String render = (encode ? "Réencodage précis" : "Assemblage sans réencodage") + label;
            report(job, render, stepStart);
            File file = new File(folder, "output" + ext);
            java.util.function.LongConsumer progress = position -> report(job, render,
                    VideoEngine.processPercent(position, duration, stepStart, span * 2 / 3));
            if (encode) engine.exact(source, ranges, file, progress);
            else engine.assembleCopy(source, parts, ranges, folder, file, progress);
            if (job.separate) engine.verifyPartLength(file, number);
            VideoEngine.Source verified = engine.verifyExport(source, file);
            int checked = stepStart + span * 2 / 3;
            if (strict) {
                ExportCuts.verify(engine, verified, job.separate ? List.of(refs.get(i)) : refs,
                        position -> report(job, "Vérification image par image" + label,
                                VideoEngine.processPercent(position, duration, checked, (stepEnd - checked) / 2)));
            }
            String name = job.separate ? String.format(Locale.ROOT, "%0" + width + "d-", number) + base + ext : base + "-montage" + ext;
            long remaining = 1000 - (android.os.SystemClock.elapsedRealtime() - lastPublication);
            if (lastPublication != 0 && remaining > 0) Thread.sleep(remaining);
            engine.awaitRunning();
            Uri uri = VideoDownloads.reserve(resolver, name, job.path);
            synchronized (this) {
                job.outputs.add(new Output(name, uri, verified.duration()));
                persist(true);
            }
            long bytes = Math.max(1, file.length());
            int storageStart = checked + (strict ? (stepEnd - checked) / 2 : 0);
            VideoDownloads.write(resolver, uri, file, engine, null,
                    written -> report(job, "Écriture dans Téléchargements" + label, storageStart
                            + (int) ((stepEnd - storageStart) * (written / (double) bytes))));
            lastPublication = android.os.SystemClock.elapsedRealtime();
            Files.delete(file.toPath());
        }
        synchronized (this) {
            job.staged = true;
            persist(true);
        }
    }

    private void publish(Job job, VideoEngine engine) throws Exception {
        List<Output> staged = List.copyOf(job.outputs);
        for (int i = 0; i < staged.size(); i++) {
            engine.awaitRunning();
            report(job, "Finalisation des fichiers…", 90 + 10 * i / staged.size());
            Uri uri = staged.get(i).uri;
            if (VideoDownloads.pending(resolver, uri) != 0) VideoDownloads.publish(resolver, uri);
        }
        transition(job, engine, () -> {
            java.util.Collections.reverse(job.outputs);
            job.state = State.COMPLETE;
            job.timeline = null;
            job.percent = 100;
            job.message = "";
        });
    }

    private void transition(Job job, VideoEngine engine, Runnable update) throws Exception {
        for (;;) {
            engine.awaitRunning();
            synchronized (this) {
                engine.checkCancelled();
                if (job.state != State.RUNNING) continue;
                update.run();
                job.engine = null;
                reap();
                return;
            }
        }
    }

    private synchronized void report(Job job, String message, int percent) {
        if (job.state != State.RUNNING) return;
        job.message = message;
        job.percent = Math.max(job.percent, percent);
    }

    private void discard(Job job) {
        List<Output> outputs;
        synchronized (this) { outputs = List.copyOf(job.outputs); }
        for (Output output : outputs) {
            try { resolver.delete(output.uri, null, null); }
            catch (RuntimeException error) { android.util.Log.w("ExportOperations", "Nettoyage d’un export incomplet", error); }
        }
        synchronized (this) {
            job.outputs.clear();
            job.staged = false;
            persist(false);
        }
    }
}
