package io.github.hhaouala.videosegmenter;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.text.format.Formatter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class CompressionPanel extends ScrollView {
    static final int PICK_VIDEO = 22;
    private static final int TEXT = 0xfff0f4fb;
    private static final int MUTED = 0xffb3bfd0;
    private final MainActivity host;
    private final VideoEngine engine;
    private final PreviewView preview;
    private final TextView name, comparison, time;
    private final Button choose;
    private final LinearLayout tasks;
    private final RadioGroup profiles;
    private final CompressionQueue queue;
    private final VideoEngine estimator;
    private final ExecutorService estimateWorker = Executors.newSingleThreadExecutor();
    private final LinkedHashMap<String, TextView> progressLabels = new LinkedHashMap<>();
    private List<CompressionQueue.View> renderedJobs = List.of();
    private List<VideoEngine.CompressionEstimate> estimates = List.of();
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

    CompressionPanel(MainActivity host, VideoEngine engine) {
        super(host);
        this.host = host;
        this.engine = engine;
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
        profiles = new RadioGroup(host);
        profiles.setOrientation(RadioGroup.VERTICAL);
        actions.addView(profiles, host.full());
        compress = host.button("Lancer la compression", true, this::compress);
        actions.addView(compress, host.full());
        content.addView(actions, host.full());
        tasks = host.column();
        content.addView(tasks, host.full());

        LinearLayout review = host.panel();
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
        name.setText("Import et mesure des quatre profils…");
        refresh();
        estimateWorker.execute(() -> {
            VideoEngine.Source imported = null;
            try {
                imported = host.importSource(uri, queue.storage(), estimator);
                List<VideoEngine.CompressionEstimate> measured = estimator.estimateCompression(imported, imported.file().getParentFile());
                VideoEngine.Source candidate = imported;
                host.runOnUiThread(() -> {
                    if (closed) {
                        MainActivity.deleteTree(candidate.file().getParentFile());
                        return;
                    }
                    staging = candidate;
                    estimates = measured;
                    estimating = false;
                    name.setText(staging.name() + " · " + size(staging.file().length())
                            + "\nTaille et temps actif estimés sur des extraits");
                    for (int i = 0; i < estimates.size(); i++) {
                        VideoEngine.CompressionEstimate estimate = estimates.get(i);
                        RadioButton option = new RadioButton(host);
                        option.setId(i + 1);
                        option.setTextColor(TEXT);
                        option.setText(estimate.profile().label + " · ≈ " + size(estimate.bytes())
                                + " · ≈ " + duration(estimate.milliseconds()));
                        option.setMinHeight(host.dp(44));
                        profiles.addView(option, host.full());
                    }
                    profiles.check(VideoEngine.CompressionProfile.NORMAL.ordinal() + 1);
                    refresh();
                });
            } catch (Exception error) {
                if (imported != null) MainActivity.deleteTree(imported.file().getParentFile());
                host.runOnUiThread(() -> {
                    if (closed) return;
                    estimating = false;
                    name.setText("MP4 · AVI · WebM");
                    refresh();
                    showError(error.getLocalizedMessage());
                });
            }
        });
    }

    private String size(long bytes) { return Formatter.formatFileSize(host, bytes); }

    private static String duration(long milliseconds) {
        long seconds = Math.max(1, Math.round(milliseconds / 1000.0));
        if (seconds < 60) return seconds + " s";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + " min " + seconds % 60 + " s";
        return minutes / 60 + " h " + minutes % 60 + " min";
    }

    private void showError(String message) {
        String explanation = message == null || message.isBlank() ? "Le traitement vidéo a échoué."
                : message.replace(host.getFilesDir().getAbsolutePath(), "[source]");
        if (explanation.length() > 900) explanation = explanation.substring(0, 900);
        new AlertDialog.Builder(host).setTitle("Traitement interrompu").setMessage(explanation)
                .setPositiveButton("Fermer", null).show();
    }

    private void discardStaging() {
        if (staging != null) MainActivity.deleteTree(staging.file().getParentFile());
        staging = null;
        estimates = List.of();
        profiles.removeAllViews();
    }

    private void compress() {
        int index = profiles.getCheckedRadioButtonId() - 1;
        if (staging == null || index < 0 || index >= estimates.size()) return;
        queue.add(staging, estimates.get(index));
        staging = null;
        discardStaging();
        name.setText("MP4 · AVI · WebM");
        startService();
        syncJobs();
        refresh();
        if (host.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !host.getPreferences(0).getBoolean("compression-notification-asked", false)) {
            host.getPreferences(0).edit().putBoolean("compression-notification-asked", true).apply();
            host.requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 29);
        }
    }

    private void startService() {
        try {
            CompressionService.start(host);
        } catch (android.app.ForegroundServiceStartNotAllowedException error) {
            queue.suspend();
            showError("Android a bloqué le démarrage du traitement. Réessayez depuis l’onglet Compresser.");
        }
    }

    private final Runnable jobTick = new Runnable() {
        @Override public void run() {
            if (closed || !isAttachedToWindow()) return;
            if (isShown()) syncJobs();
            postDelayed(this, 750);
        }
    };

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        post(jobTick);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(jobTick);
        super.onDetachedFromWindow();
    }

    private void syncJobs() {
        List<CompressionQueue.View> jobs = queue.list();
        if (!sameRows(jobs, renderedJobs)) {
            tasks.removeAllViews();
            progressLabels.clear();
            for (CompressionQueue.View job : jobs) addTask(job);
        }
        for (CompressionQueue.View job : jobs) {
            TextView label = progressLabels.get(job.id());
            if (label != null) label.setText(jobStatus(job));
        }
        renderedJobs = jobs;
    }

    private static boolean sameRows(List<CompressionQueue.View> current, List<CompressionQueue.View> previous) {
        if (current.size() != previous.size()) return false;
        for (int i = 0; i < current.size(); i++) {
            CompressionQueue.View a = current.get(i), b = previous.get(i);
            if (!a.id().equals(b.id()) || a.state() != b.state() || a.saved() != b.saved()) return false;
        }
        return true;
    }

    private String jobStatus(CompressionQueue.View job) {
        return switch (job.state()) {
            case QUEUED -> "En attente";
            case RUNNING -> "Compression et vérification · " + job.percent() + " %";
            case PAUSED -> "En pause · " + job.percent() + " %" + (job.error().isEmpty() ? "" : "\n" + job.error());
            case COMPLETE -> job.resultBytes() < job.original().length()
                    ? size(job.resultBytes()) + " · Images, son et horodatages vérifiés"
                            + (job.saved() ? " · Enregistrée" : "")
                    : "Aucun gain sans perte · Original conservé";
            case FAILED -> "Traitement interrompu";
            case CANCELLED -> "Annulée";
        };
    }

    private void addTask(CompressionQueue.View job) {
        LinearLayout card = host.panel();
        card.addView(host.label(job.name(), 15, TEXT, true), host.full());
        card.addView(host.label(job.profile().label + " · ≈ " + size(job.estimateBytes()) + " · ≈ "
                + duration(job.estimateMillis()), 13, MUTED, false), host.full());
        TextView state = host.label("", 13, TEXT, false);
        progressLabels.put(job.id(), state);
        card.addView(state, host.full());
        LinearLayout buttons = host.row();
        switch (job.state()) {
            case QUEUED, RUNNING -> {
                buttons.addView(host.button("Mettre en pause", false, () -> {
                    queue.pause(job.id());
                    syncJobs();
                }), host.weight());
                addCancel(buttons, job);
            }
            case PAUSED -> {
                buttons.addView(host.button("Reprendre", true, () -> {
                    queue.resume(job.id());
                    startService();
                    syncJobs();
                }), host.weight());
                addCancel(buttons, job);
            }
            case COMPLETE -> buttons.addView(host.button("Comparer", true, () -> inspect(job)), host.weight());
            case FAILED -> buttons.addView(host.button("Détails", false, () -> showError(job.error())), host.weight());
            case CANCELLED -> { }
        }
        if (job.state() == CompressionQueue.State.COMPLETE || job.state() == CompressionQueue.State.FAILED
                || job.state() == CompressionQueue.State.CANCELLED) {
            buttons.addView(host.button("Retirer", false, () -> new AlertDialog.Builder(host)
                    .setTitle("Retirer la tâche ?").setMessage("La copie de travail et le résultat dans l’application seront effacés.")
                    .setNegativeButton("Garder", null).setPositiveButton("Retirer", (dialog, which) -> {
                        if (job.id().equals(selectedId)) closePreview();
                        if (!queue.forget(job.id())) showError("L’annulation est en cours. Réessayez dans un instant.");
                        syncJobs();
                    }).show()), host.weight());
        }
        card.addView(buttons, host.full());
        tasks.addView(card, host.full());
    }

    private void addCancel(LinearLayout buttons, CompressionQueue.View job) {
        buttons.addView(host.button("Annuler", false, () -> {
            queue.cancel(job.id());
            syncJobs();
        }), host.weight());
    }

    private void inspect(CompressionQueue.View job) {
        host.startJob("Ouverture de la comparaison…", () -> engine.probe(job.original(), job.name()), imported -> {
            closePreview();
            selectedId = job.id();
            source = imported;
            result = new VideoEngine.Compression(job.result(), job.original().length(), job.resultBytes());
            saved = job.saved();
            comparison.setText(job.name() + "\nOriginal · " + size(result.originalBytes()) + "\nRésultat · "
                    + size(result.resultBytes()) + (result.savedSpace() ? "\nImages, son et horodatages vérifiés" : "\nOriginal conservé"));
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
        host.startJob("Préparation d’un aperçu compatible…", () -> {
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
        host.startJob("Enregistrement du résultat…", () -> host.saveDownload(output, basename + "-compresse" + suffix), uri -> {
            queue.saved(id);
            saved = true;
            syncJobs();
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
        save.setEnabled(result != null && result.savedSpace() && !saved);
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

    void close() {
        closed = true;
        removeCallbacks(jobTick);
        estimator.cancel();
        estimateWorker.shutdownNow();
        discardStaging();
        closePreview();
    }
}
