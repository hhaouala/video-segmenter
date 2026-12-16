package io.github.hhaouala.videosegmenter;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.text.format.Formatter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.File;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class CompressionPanel extends ScrollView {
    static final int PICK_VIDEO = 22;
    private static final int TEXT = 0xfff0f4fb;
    private static final int MUTED = 0xffb3bfd0;
    private final MainActivity host;
    private final VideoEngine engine;
    private final PanelWorker reviewWorker;
    private final PreviewView preview;
    private final TextView name, comparison, time, reviewStatus;
    private final Button choose;
    private final CompressionControls.Tasks tasks;
    private final CompressionControls.Profiles profiles;
    private final CompressionQueue queue;
    private final VideoEngine estimator;
    private final ExecutorService estimateWorker = Executors.newSingleThreadExecutor();
    private VideoEngine.Source staging;
    private String selectedId;
    private boolean estimating;
    private boolean closed;
    private final Button compress, original, reduced, play, save;
    private final SeekBar seek;
    private VideoEngine.Source source;
    private VideoEngine.Compression result;
    private boolean showingReduced;
    private boolean proxyAttempted;
    private boolean saved;

    CompressionPanel(MainActivity host) {
        super(host);
        this.host = host;
        reviewWorker = new PanelWorker(host);
        engine = reviewWorker.engine;
        queue = CompressionQueue.get(host);
        estimator = new VideoEngine(host.getApplicationInfo().nativeLibraryDir);
        LinearLayout content = host.column();
        content.setPadding(host.dp(12), host.dp(8), host.dp(12), host.dp(20));
        addView(content, new LayoutParams(-1, -2));

        LinearLayout actions = host.panel();
        choose = host.button("Choisir une vidéo", false, this::pick);
        actions.addView(choose, host.full());
        name = host.label("MP4 · AVI · WebM", 13, MUTED, false);
        actions.addView(name, host.full());
        profiles = new CompressionControls.Profiles(host);
        actions.addView(profiles, host.full());
        compress = host.button("Lancer la compression", true, this::compress);
        actions.addView(compress, host.full());
        content.addView(actions, host.full());
        tasks = new CompressionControls.Tasks(host, queue, false, this::inspect, id -> {
            if (id.equals(selectedId)) closePreview();
        });
        content.addView(tasks, host.full());

        LinearLayout review = host.panel();
        reviewStatus = host.label("", 13, MUTED, false);
        review.addView(reviewStatus, host.full());
        comparison = host.label("", 14, TEXT, false);
        review.addView(comparison, host.full());
        LinearLayout variants = host.row();
        original = host.button("Original", false, () -> switchPreview(false, true));
        reduced = host.button("Résultat", false, () -> switchPreview(true, true));
        variants.addView(original, host.weight());
        variants.addView(reduced, host.weight());
        review.addView(variants, host.full());

        preview = new PreviewView(host);
        preview.setContentDescription("Aperçu de la comparaison");
        preview.setListener(new PreviewView.Listener() {
            @Override public void ready() { refresh(); }
            @Override public void failed() { previewFailed(); }
            @Override public void ended() { pause(); }
        });
        review.addView(preview, new LinearLayout.LayoutParams(-1, host.dp(216)));
        seek = new SeekBar(host);
        seek.setContentDescription("Position dans la vidéo");
        seek.setMax(10000);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser && source != null) preview.seek(source.duration() * value / bar.getMax());
            }
        });
        review.addView(seek, host.full());
        LinearLayout playback = host.row();
        time = host.label("", 12, TEXT, true);
        playback.addView(time, host.weight());
        play = host.button("Lire", false, this::toggle);
        playback.addView(play);
        review.addView(playback);
        save = host.button("Confirmer et enregistrer", true, this::save);
        review.addView(save, host.full());
        content.addView(review, host.full());
        refresh();
    }

    private void pick() {
        pause();
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "application/octet-stream"});
        host.startActivityForResult(intent, PICK_VIDEO);
    }

    void selection(Uri uri) {
        if (closed || estimating) return;
        discardStaging();
        estimating = true;
        name.setText("Import et mesure des trois profils…");
        refresh();
        estimateWorker.execute(() -> {
            VideoEngine.Source imported = null;
            try {
                imported = host.importSource(uri, queue.storage(), estimator);
                List<VideoEngine.CompressionEstimate> measured = estimator.estimateQuality(imported, imported.file().getParentFile(), percent -> {});
                VideoEngine.Source candidate = imported;
                host.runOnUiThread(() -> {
                    if (closed) {
                        MainActivity.deleteTree(candidate.file().getParentFile());
                        return;
                    }
                    staging = candidate;
                    estimating = false;
                    name.setText(staging.name() + " · " + size(staging.file().length())
                            + "\nTaille et temps actif estimés sur des extraits · Résolution conservée");
                    profiles.show(measured);
                    refresh();
                });
            } catch (Exception error) {
                if (imported != null) MainActivity.deleteTree(imported.file().getParentFile());
                host.runOnUiThread(() -> {
                    if (closed) return;
                    estimating = false;
                    name.setText("MP4 · AVI · WebM");
                    refresh();
                    CompressionControls.showError(host, error.getLocalizedMessage());
                });
            }
        });
    }

    private String size(long bytes) { return Formatter.formatFileSize(host, bytes); }

    private void discardStaging() {
        if (staging != null) MainActivity.deleteTree(staging.file().getParentFile());
        staging = null;
        profiles.show(List.of());
    }

    private void compress() {
        var estimate = profiles.selected();
        if (staging == null || estimate == null) return;
        queue.add(staging, estimate);
        staging = null;
        discardStaging();
        name.setText("MP4 · AVI · WebM");
        CompressionControls.startService(host, queue);
        tasks.syncJobs();
        refresh();
    }

    private void inspect(CompressionQueue.View job) {
        reviewJob("Ouverture de la comparaison…", () -> engine.probe(job.original(), job.name()), imported -> {
            closePreview();
            selectedId = job.id();
            source = imported;
            result = new VideoEngine.Compression(job.result(), job.original().length(), job.resultBytes());
            saved = job.saved();
            comparison.setText(job.name() + "\nOriginal · " + size(result.originalBytes()) + "\nRésultat · "
                    + size(result.resultBytes()) + (result.savedSpace() ? (job.lossy() ? "\nVidéo et son contrôlés" : "\nImages, son et horodatages vérifiés")
                            : "\nOriginal conservé"));
            switchPreview(result.savedSpace(), false);
            post(() -> smoothScrollTo(0, ((android.view.View) preview.getParent()).getTop()));
        });
    }

    private void switchPreview(boolean revised, boolean retainPosition) {
        if (source == null || (revised && (result == null || !result.savedSpace()))) return;
        long position = retainPosition ? preview.currentTime() : 0;
        pause();
        showingReduced = revised;
        proxyAttempted = false;
        preview.open(activeFile(), position);
        refresh();
    }

    private File activeFile() { return showingReduced ? result.file() : source.file(); }

    private void previewFailed() {
        if (source == null) return;
        if (proxyAttempted) {
            new AlertDialog.Builder(host).setTitle("Aperçu indisponible")
                    .setMessage("Le lecteur n’a pas pu ouvrir ce format ou ce codec.")
                    .setPositiveButton("Fermer", null).show();
            refresh();
            return;
        }
        proxyAttempted = true;
        File input = activeFile();
        File proxy = new File(source.file().getParentFile(), showingReduced ? "apercu-resultat.mp4" : "apercu-original.mp4");
        reviewJob("Préparation d’un aperçu compatible…", () -> {
            if (!proxy.isFile()) {
                try { engine.preview(engine.probe(input, input.getName()), proxy); }
                catch (Exception error) { java.nio.file.Files.deleteIfExists(proxy.toPath()); throw error; }
            }
            return proxy;
        }, output -> {
            if (source != null && input.equals(activeFile())) preview.open(output, preview.currentTime());
        });
    }

    private void save() {
        if (result == null || !result.savedSpace() || saved) return;
        String suffix = source.extension();
        String basename = source.name().substring(0, source.name().length() - suffix.length());
        String id = selectedId;
        File output = result.file();
        reviewJob("Enregistrement du résultat…", () -> VideoDownloads.save(host.getContentResolver(), output,
                basename + "-compresse" + suffix, VideoDownloads.DIRECTORY, engine), uri -> {
            queue.saved(id);
            saved = true;
            tasks.syncJobs();
            refresh();
            new AlertDialog.Builder(host).setTitle("Vidéo enregistrée")
                    .setMessage("Le résultat est dans Téléchargements / Video Segmenter.")
                    .setPositiveButton("Fermer", null).show();
        });
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            if (preview.isPlaying()) postDelayed(this, 100);
        }
    };

    private void toggle() {
        if (!preview.ready()) return;
        if (preview.isPlaying()) {
            pause();
            return;
        }
        if (preview.currentTime() >= source.duration() - 50) preview.seek(0);
        preview.play();
        removeCallbacks(tick);
        post(tick);
    }

    void pause() {
        removeCallbacks(tick);
        preview.pause();
        refresh();
    }

    private void refresh() {
        choose.setEnabled(!estimating);
        compress.setEnabled(staging != null);
        original.setEnabled(source != null);
        original.setSelected(source != null && !showingReduced);
        reduced.setEnabled(result != null && result.savedSpace());
        reduced.setSelected(showingReduced);
        save.setEnabled(result != null && result.savedSpace() && !saved && !reviewWorker.busy());
        play.setEnabled(preview.ready());
        play.setText(preview.isPlaying() ? "Pause" : "Lire");
        seek.setEnabled(preview.ready());
        if (source != null) {
            long position = preview.currentTime();
            seek.setProgress((int) Math.min(seek.getMax(), position * seek.getMax() / Math.max(1, source.duration())));
            time.setText(MainActivity.format(position) + " / " + MainActivity.format(source.duration()));
        }
    }

    private void closePreview() {
        pause();
        preview.close();
        source = null;
        result = null;
        selectedId = null;
        comparison.setText("");
        time.setText("");
        seek.setProgress(0);
        showingReduced = proxyAttempted = saved = false;
        refresh();
    }

    private <T> void reviewJob(String message, MainActivity.Job<T> task, java.util.function.Consumer<T> done) {
        if (reviewWorker.busy()) return;
        reviewStatus.setText(message);
        reviewWorker.run(task, value -> {
            reviewStatus.setText("");
            done.accept(value);
            refresh();
        }, error -> {
            reviewStatus.setText("");
            CompressionControls.showError(host, error.getLocalizedMessage());
            refresh();
        });
        refresh();
    }

    void close() {
        closed = true;
        reviewWorker.close();
        estimator.cancel();
        estimateWorker.shutdownNow();
        discardStaging();
        closePreview();
    }
}
