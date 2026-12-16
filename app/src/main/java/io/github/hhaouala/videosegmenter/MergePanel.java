package io.github.hhaouala.videosegmenter;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.format.DateFormat;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

final class MergePanel extends ScrollView {
    static final int PICK_VIDEOS = 21;
    private static final int TEXT = 0xfff0f4fb;
    private static final int MUTED = 0xffb3bfd0;
    private static final int AMBER = 0xffffb84f;

    static { System.loadLibrary("storagedate"); }
    static native long storageCreationTime(int fd);

    private record Result(CompressionQueue.View job, long duration) {}
    private record Deletion(int count, List<CompressionQueue.MergeSource> remaining) {}
    private record Card(TextView title, TextView state) {}
    private record DetailLayout(MergeOperations.Phase phase, MergeOperations.State state, String name,
                                List<MergeProcessing.Segment> segments, String conversion,
                                CompressionQueue.State compression, boolean expanded) {}

    private final MainActivity host;
    private final VideoEngine engine;
    private final ContentResolver resolver;
    private final PanelWorker reviewWorker;
    private final MergeProcessing reviewProcessing;
    private final LinearLayout home, cardsContainer, detail, operationBody, review, player;
    private final TextView emptyOperations, homeStatus;
    private final MergeOperations operations;
    private final CompressionQueue queue;
    private final LinkedHashMap<String, Card> cards = new LinkedHashMap<>();
    private TextView fusionState, compressionState;
    private android.widget.ProgressBar fusionProgress, compressionProgress;
    private String operationId;
    private long reviewGeneration;
    private boolean expanded;
    private DetailLayout layout;
    private final PreviewView preview;
    private final SeekBar seek;
    private final TextView status, time, comparison;
    private final Button play, fullscreen, confirm, delete, original, compressed;
    private List<CompressionQueue.MergeSource> deletable = List.of();
    private Result result;
    private Dialog fullscreenDialog;
    private boolean played, confirmed, triedProxy, showingOriginal;

    MergePanel(MainActivity host) {
        super(host);
        this.host = host;
        reviewWorker = new PanelWorker(host);
        engine = reviewWorker.engine;
        reviewProcessing = new MergeProcessing(host, engine);
        resolver = host.getContentResolver();
        queue = CompressionQueue.get(host);
        operations = MergeOperations.get(host);
        LinearLayout content = host.column();
        content.setPadding(host.dp(12), host.dp(8), host.dp(12), host.dp(20));
        addView(content, new LayoutParams(-1, -2));

        home = host.column();
        LinearLayout selection = host.panel();
        selection.addView(host.button("Nouvelle fusion", true, this::pick), host.full());
        selection.addView(host.label("Choisissez au moins deux vidéos.", 13, MUTED, false), host.full());
        homeStatus = host.label("", 13, MUTED, false);
        selection.addView(homeStatus, host.full());
        home.addView(selection, host.full());
        home.addView(host.label("Opérations", 18, TEXT, true), host.full());
        emptyOperations = host.label("Les fusions apparaissent ici après sélection.", 13, MUTED, false);
        home.addView(emptyOperations, host.full());
        cardsContainer = host.column();
        home.addView(cardsContainer, host.full());
        home.addView(new CompressionControls.Tasks(host, queue, true, this::inspect, id -> {
            if (result != null && id.equals(result.job.id())) clearResult();
        }), host.full());
        content.addView(home, host.full());

        detail = host.column();
        detail.setVisibility(GONE);
        detail.addView(host.button("Retour aux opérations", false, this::backToOperations), host.full());
        operationBody = host.column();
        detail.addView(operationBody, host.full());
        content.addView(detail, host.full());
        status = host.label("", 13, MUTED, false);
        content.addView(status, host.full());

        review = host.panel();
        review.addView(host.label("Aperçu de la fusion", 16, TEXT, false));
        comparison = host.label("", 13, MUTED, false);
        review.addView(comparison, host.full());
        player = host.column();
        review.addView(player, host.full());
        LinearLayout variants = host.row();
        original = host.button("Original", false, () -> switchPreview(true, true));
        compressed = host.button("Résultat", false, () -> switchPreview(false, true));
        variants.addView(original, host.weight());
        variants.addView(compressed, host.weight());
        player.addView(variants, host.full());
        preview = new PreviewView(host);
        preview.setContentDescription("Vidéo fusionnée");
        preview.setListener(new PreviewView.Listener() {
            @Override public void ready() { refresh(); }
            @Override public void failed() { previewFailed(); }
            @Override public void ended() { preview.pause(); refresh(); }
        });
        player.addView(preview, new LinearLayout.LayoutParams(-1, host.dp(216)));
        seek = new SeekBar(host);
        seek.setContentDescription("Position dans la vidéo fusionnée");
        seek.setMax(10000);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser && result != null) preview.seek(result.duration * value / bar.getMax());
            }
        });
        player.addView(seek, host.full());
        LinearLayout playback = host.row();
        time = host.label("", 12, AMBER, true);
        playback.addView(time, host.weight());
        play = host.button("Lire", false, this::togglePlayback);
        playback.addView(play);
        fullscreen = host.button("Plein écran", false, this::fullscreen);
        playback.addView(fullscreen);
        player.addView(playback);
        confirm = host.button("Confirmer le résultat", true, this::confirm);
        review.addView(confirm, host.full());
        delete = host.button("Supprimer les sources", false, this::askToDelete);
        review.addView(delete, host.full());
        content.addView(review, host.full());
        refresh();
    }

    private void pick() {
        pause();
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "application/octet-stream", "application/x-matroska"})
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        host.startActivityForResult(intent, PICK_VIDEOS);
    }

    void selection(Intent data) {
        LinkedHashSet<Uri> uris = new LinkedHashSet<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri uri = data.getClipData().getItemAt(i).getUri();
                if (uri != null) uris.add(uri);
            }
        }
        if (data.getData() != null) uris.add(data.getData());
        if (uris.size() < 2) {
            homeStatus.setText("Sélectionnez au moins deux vidéos.");
            return;
        }
        operations.add(List.copyOf(uris));
        homeStatus.setText("");
        sync();
        CompressionControls.startService(host, queue);
    }

    private static String count(int segments) { return segments + (segments == 1 ? " segment" : " segments"); }

    private final Runnable updates = new Runnable() {
        @Override public void run() {
            if (!isAttachedToWindow()) return;
            if (isShown()) sync();
            postDelayed(this, 650);
        }
    };

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        post(updates);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(updates);
        super.onDetachedFromWindow();
    }

    boolean backToOperations() {
        if (operationId == null && result == null) return false;
        operationId = null;
        layout = null;
        expanded = false;
        clearResult();
        home.setVisibility(VISIBLE);
        detail.setVisibility(GONE);
        post(() -> scrollTo(0, 0));
        sync();
        return true;
    }

    private void showOperation(String id) {
        clearResult();
        operationId = id;
        layout = null;
        expanded = false;
        home.setVisibility(GONE);
        detail.setVisibility(VISIBLE);
        post(() -> scrollTo(0, 0));
        sync();
    }

    private void sync() {
        List<MergeOperations.View> views = operations.list();
        var linked = new java.util.HashMap<String, CompressionQueue.View>();
        for (CompressionQueue.View job : queue.list()) {
            if (!job.operationId().isEmpty()) linked.put(job.operationId(), job);
        }

        if (operationId == null) {
            if (!cards.keySet().equals(views.stream().map(MergeOperations.View::id).collect(java.util.stream.Collectors.toSet()))) {
                cards.clear();
                cardsContainer.removeAllViews();
                for (int i = views.size() - 1; i >= 0; i--) {
                    MergeOperations.View operation = views.get(i);
                    LinearLayout card = host.panel();
                    TextView title = host.label("", 16, TEXT, true);
                    TextView state = host.label("", 13, MUTED, false);
                    card.addView(title, host.full());
                    card.addView(state, host.full());
                    card.addView(host.button("Voir l’opération", false, () -> showOperation(operation.id())), host.full());
                    cards.put(operation.id(), new Card(title, state));
                    cardsContainer.addView(card, host.full());
                }
            }
            emptyOperations.setVisibility(views.isEmpty() ? VISIBLE : GONE);
            for (MergeOperations.View op : views) {
                Card card = cards.get(op.id());
                TextView title = card.title;
                title.setText(op.name() + " · " + count(op.count()));
                CompressionQueue.View job = linked.get(op.id());
                String compressionState = job == null ? measurementStatus(op) : compressionStatus(job);
                card.state.setText("Fusion · " + fusionStatus(op) + "\nCompression · " + compressionState);
            }
            return;
        }

        for (MergeOperations.View op : views) {
            if (!op.id().equals(operationId)) continue;
            CompressionQueue.View job = linked.get(op.id());
            DetailLayout now = new DetailLayout(op.phase(), op.state(), op.name(), op.segments(), op.conversion(),
                    job == null ? null : job.state(), expanded);
            if (!now.equals(layout)) {
                buildOperation(op, job);
                layout = now;
            }
            fusionState.setText(fusionStatus(op));
            fusionProgress.setProgress(op.assembled() ? 100 : op.percent());
            compressionState.setText(job == null ? measurementStatus(op) : compressionStatus(job));
            compressionProgress.setProgress(job == null ? (op.assembled() ? op.percent() : 0) : job.percent());
            return;
        }
        backToOperations();
    }

    private static String fusionStatus(MergeOperations.View op) {
        if (op.assembled()) return "Assemblage terminé";
        return operationStatus(op);
    }

    private static String measurementStatus(MergeOperations.View op) {
        if (!op.assembled()) return "En attente de l’assemblage";
        return op.state() == MergeOperations.State.READY ? "Profils prêts · Choisissez une option" : operationStatus(op);
    }

    private static String operationStatus(MergeOperations.View op) {
        return switch (op.state()) {
            case QUEUED -> "En file d’attente";
            case RUNNING -> (op.message().isEmpty() ? "Démarrage…" : op.message()) + " · " + op.percent() + " %";
            case PAUSED -> "En pause · " + op.percent() + " %";
            case APPROVAL -> "Conversion à confirmer";
            case READY -> "Terminé";
            case FAILED -> "Traitement interrompu";
            case CANCELLED -> "Annulé";
        };
    }

    private String compressionStatus(CompressionQueue.View job) {
        String stage = job.exportOnly() ? "Enregistrement direct" : job.profileLabel();
        return stage + " · " + switch (job.state()) {
            case QUEUED -> "En file d’attente";
            case RUNNING -> (job.exportOnly() || job.percent() >= 95 ? "Enregistrement" : "Compression et vérification")
                    + " · " + job.percent() + " %";
            case PAUSED -> "En pause · " + job.percent() + " %";
            case COMPLETE -> "Enregistrée · " + CompressionControls.size(host, job.resultBytes());
            case FAILED -> "Traitement interrompu";
            case CANCELLED -> "Annulé";
        };
    }

    private void buildOperation(MergeOperations.View op, CompressionQueue.View job) {
        operationBody.removeAllViews();
        operationBody.addView(host.label(op.name(), 18, TEXT, true), host.full());

        LinearLayout assembly = host.panel();
        assembly.addView(host.label("Fusion", 16, TEXT, true), host.full());
        fusionState = host.label("", 13, TEXT, false);
        assembly.addView(fusionState, host.full());
        fusionProgress = progressBar(assembly);
        if (!op.conversion().isEmpty()) assembly.addView(host.label(op.conversion(), 12, MUTED, false), host.full());
        if (!op.assembled()) assemblyActions(assembly, op);
        operationBody.addView(assembly, host.full());

        LinearLayout encoding = host.panel();
        encoding.addView(host.label("Compression", 16, TEXT, true), host.full());
        compressionState = host.label("", 13, TEXT, false);
        encoding.addView(compressionState, host.full());
        compressionProgress = progressBar(encoding);
        if (job != null) compressionActions(encoding, job);
        else if (op.assembled()) {
            encoding.addView(host.label("Fusion assemblée · " + CompressionControls.size(host, op.merged().length()),
                    13, MUTED, false), host.full());
            if (op.state() == MergeOperations.State.READY) {
                CompressionControls.Profiles profiles = new CompressionControls.Profiles(host);
                profiles.show(op.estimates());
                boolean smallGain = op.estimates().stream().allMatch(estimate -> estimate.bytes() >= op.merged().length() * 0.999);
                encoding.addView(host.label(smallGain ? "Aucun gain significatif estimé sur les extraits."
                        : "Taille finale et temps actif estimés sur des extraits. La résolution est conservée.", 13, MUTED, false), host.full());
                encoding.addView(profiles, host.full());
                encoding.addView(host.button("Lancer la compression", !smallGain,
                        () -> launchCompression(op, profiles.selected())), host.full());
            } else {
                assemblyActions(encoding, op);
            }
            if (mayExport(op.state())) {
                String originalSize = CompressionControls.size(host, op.merged().length());
                boolean directRecommended = op.estimates().stream().allMatch(estimate -> estimate.bytes() >= op.merged().length() * 0.999);
                encoding.addView(host.button("Enregistrer sans compression · " + originalSize, directRecommended,
                        () -> launchCompression(op, null)), host.full());
            }
        }
        operationBody.addView(encoding, host.full());

        LinearLayout segments = host.panel();
        segments.addView(host.button(count(op.count()) + (expanded ? " · Masquer" : " · Voir la liste"), false, () -> {
            expanded = !expanded;
            sync();
        }), host.full());
        if (expanded) {
            if (op.segments().isEmpty()) segments.addView(host.label("Ordre en cours d’analyse", 13, MUTED, false));
            for (int i = 0; i < op.segments().size(); i++) {
                MergeProcessing.Segment segment = op.segments().get(i);
                segments.addView(host.label((i + 1) + ". " + segment.name(), 14, TEXT, false), host.full());
                String date = segment.time() <= 0 ? "" : " · " + DateFormat.getDateFormat(host).format(new Date(segment.time()))
                        + " " + DateFormat.getTimeFormat(host).format(new Date(segment.time()));
                segments.addView(host.label(segment.dateLabel() + date, 12, MUTED, false), host.full());
            }
        }
        operationBody.addView(segments, host.full());

        boolean finished = job == null ? mayExport(op.state()) : switch (job.state()) {
            case COMPLETE, FAILED, CANCELLED -> true;
            default -> false;
        };
        if (finished) operationBody.addView(host.button("Retirer l’opération", false, () -> askToForget(op, job)), host.full());
    }

    private static boolean mayExport(MergeOperations.State state) {
        return state == MergeOperations.State.READY || state == MergeOperations.State.CANCELLED || state == MergeOperations.State.FAILED;
    }

    private android.widget.ProgressBar progressBar(LinearLayout panel) {
        var bar = new android.widget.ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        panel.addView(bar, host.full());
        return bar;
    }

    private void assemblyActions(LinearLayout panel, MergeOperations.View op) {
        String action = op.assembled() ? "la mesure" : "la fusion";
        LinearLayout row = host.row();
        switch (op.state()) {
            case RUNNING, QUEUED -> {
                row.addView(host.button("Mettre en pause", false, () -> {
                    operations.pause(op.id());
                    sync();
                }), host.weight());
                addCancel(row, op.id(), action);
            }
            case PAUSED -> {
                row.addView(host.button("Reprendre", true, () -> resume(op.id())), host.weight());
                addCancel(row, op.id(), action);
                if (!op.message().isEmpty()) panel.addView(host.label(op.message(), 12, MUTED, false), host.full());
            }
            case APPROVAL -> {
                panel.addView(host.button("Convertir et fusionner", true, () -> {
                    operations.approve(op.id());
                    startService();
                }), host.full());
                addCancel(row, op.id(), action);
            }
            case FAILED, CANCELLED -> {
                panel.addView(host.button("Relancer " + action, false, () -> resume(op.id())), host.full());
                if (op.state() == MergeOperations.State.FAILED) {
                    panel.addView(host.button("Voir l’erreur", false, () -> CompressionControls.showError(host, op.message())), host.full());
                }
            }
            case READY -> { }
        }
        if (row.getChildCount() > 0) panel.addView(row, host.full());
    }

    private void addCancel(LinearLayout row, String id, String action) {
        row.addView(host.button("Annuler " + action, false, () -> {
            operations.cancel(id);
            sync();
        }), host.weight());
    }

    private void resume(String id) {
        operations.resume(id);
        startService();
    }

    private void startService() {
        CompressionControls.startService(host, queue);
        sync();
    }

    private void launchCompression(MergeOperations.View op, VideoEngine.CompressionEstimate estimate) {
        queue.addOperation(op.id(), op.name(), op.merged(), estimate, op.sources());
        startService();
    }

    private void compressionActions(LinearLayout panel, CompressionQueue.View job) {
        if (!job.exportOnly()) {
            panel.addView(host.label(CompressionControls.description(job.profileLabel(), host, job.estimateBytes(), job.estimateMillis()),
                    13, MUTED, false), host.full());
        }
        switch (job.state()) {
            case QUEUED, RUNNING, PAUSED -> {
                LinearLayout row = host.row();
                boolean paused = job.state() == CompressionQueue.State.PAUSED;
                row.addView(host.button(paused ? "Reprendre" : "Mettre en pause", paused, () -> {
                    if (paused) {
                        queue.resume(job.id());
                        startService();
                    } else {
                        queue.pause(job.id());
                        sync();
                    }
                }), host.weight());
                row.addView(host.button("Annuler", false, () -> {
                    queue.cancel(job.id());
                    sync();
                }), host.weight());
                panel.addView(row, host.full());
                if (paused && !job.error().isEmpty()) panel.addView(host.label(job.error(), 12, MUTED, false), host.full());
            }
            case COMPLETE -> panel.addView(host.button("Aperçu et comparaison", true, () -> inspect(job)), host.full());
            case FAILED, CANCELLED -> {
                if (job.state() == CompressionQueue.State.FAILED) {
                    panel.addView(host.button("Voir l’erreur", false, () -> CompressionControls.showError(host, job.error())), host.full());
                }
                panel.addView(host.button("Revenir aux options", false, () -> {
                    if (queue.forget(job.id())) sync();
                    else status.setText("Attendez la fin de l’annulation.");
                }), host.full());
            }
        }
    }

    private void askToForget(MergeOperations.View op, CompressionQueue.View job) {
        if (reviewWorker.busy()) return;
        new AlertDialog.Builder(host).setTitle("Retirer l’opération ?")
                .setMessage("Les copies de travail seront effacées.")
                .setNegativeButton("Garder", null).setPositiveButton("Retirer", (dialog, button) -> {
                    clearResult();
                    if ((job == null || queue.forget(job.id())) && operations.forget(op.id())) backToOperations();
                    else status.setText("Attendez la fin du traitement.");
                }).show();
    }

    private void inspect(CompressionQueue.View selected) {
        CompressionQueue.View job = queue.find(selected.id());
        if (job == null) return;
        reviewJob("Ouverture de la comparaison…", () -> engine.probe(job.result(), job.name()), source -> {
            clearResult();
            result = new Result(job, source.duration());
            deletable = job.mergeSources();
            String before = CompressionControls.size(host, job.original().length());
            String after = CompressionControls.size(host, job.resultBytes());
            boolean reduced = job.resultBytes() < job.original().length();
            comparison.setText(job.name() + " · " + (job.exportOnly() ? "Enregistrement direct" : job.profileLabel())
                    + "\nOriginal · " + before + "\nRésultat · " + after
                    + (reduced ? (job.lossy() ? "\nVidéo et son contrôlés" : "\nImages, son et horodatages vérifiés")
                            : job.exportOnly() ? "" : "\nAucun gain · Fusion originale enregistrée"));
            status.setText("Fusion enregistrée dans Téléchargements / Video Segmenter.");
            switchPreview(false, false);
            post(() -> smoothScrollTo(0, review.getTop()));
        });
    }

    private void switchPreview(boolean useOriginal, boolean retainPosition) {
        if (result == null || (useOriginal && result.job.original().equals(result.job.result()))) return;
        long position = retainPosition ? preview.currentTime() : 0;
        pause();
        showingOriginal = useOriginal;
        triedProxy = false;
        played = false;
        preview.open(activeFile(), position);
        refresh();
    }

    private File activeFile() { return showingOriginal ? result.job.original() : result.job.result(); }

    private void previewFailed() {
        if (result == null) return;
        if (triedProxy) {
            status.setText("Aperçu indisponible. Les sources sont conservées.");
            refresh();
            return;
        }
        triedProxy = true;
        File input = activeFile();
        File proxy = new File(result.job.original().getParentFile(), showingOriginal ? "apercu-original.mp4" : "apercu-resultat.mp4");
        reviewJob("Préparation de l’aperçu…", () -> {
            if (!proxy.isFile()) {
                try { engine.preview(engine.probe(input, input.getName()), proxy); }
                catch (Exception error) { Files.deleteIfExists(proxy.toPath()); throw error; }
            }
            return proxy;
        }, output -> {
            if (result != null && input.equals(activeFile())) preview.open(output, preview.currentTime());
        });
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!showingOriginal && preview.ready() && !preview.isSeeking() && preview.currentTime() > 0) played = true;
            refresh();
            if (preview.isPlaying()) postDelayed(this, 100);
        }
    };

    private void togglePlayback() {
        if (!preview.ready() || result == null) return;
        if (preview.isPlaying()) {
            pause();
            return;
        }
        if (preview.currentTime() >= result.duration - 50) preview.seek(0);
        preview.play();
        removeCallbacks(tick);
        post(tick);
    }

    private void confirm() {
        if (!played || showingOriginal || !preview.ready() || result == null) return;
        pause();
        confirmed = true;
        status.setText("Résultat confirmé. Vous pouvez supprimer les sources.");
        refresh();
    }

    private void askToDelete() {
        if (!confirmed || deletable.isEmpty() || result == null) return;
        new AlertDialog.Builder(host).setTitle("Supprimer définitivement les sources ?")
                .setMessage(deletable.size() + " fichiers sources sont concernés. La fusion enregistrée est conservée.")
                .setNegativeButton("Annuler", null)
                .setPositiveButton("Supprimer", (dialog, button) -> deleteSources()).show();
    }

    private void deleteSources() {
        Result validated = result;
        List<CompressionQueue.MergeSource> selected = deletable;
        reviewJob("Vérification et suppression des sources…", () -> {
            try (InputStream exported = reviewProcessing.open(validated.job.exportUri())) {
                if (!java.util.HexFormat.of().formatHex(reviewProcessing.digest(exported, null)).equals(validated.job.exportDigest())) {
                    throw new IOException("Le fichier fusionné a changé ou n’est plus lisible. Les sources sont conservées.");
                }
            }
            ArrayList<CompressionQueue.MergeSource> remaining = new ArrayList<>();
            int deleted = 0;
            for (CompressionQueue.MergeSource fingerprint : selected) {
                try {
                    byte[] current;
                    try (InputStream original = reviewProcessing.open(fingerprint.uri())) { current = reviewProcessing.digest(original, null); }
                    if (java.util.HexFormat.of().formatHex(current).equals(fingerprint.digest())
                            && DocumentsContract.deleteDocument(resolver, fingerprint.uri())) {
                        deleted++;
                    } else remaining.add(fingerprint);
                } catch (Exception error) {
                    remaining.add(fingerprint);
                }
            }
            queue.updateMergeSources(validated.job.id(), remaining);
            return new Deletion(deleted, remaining);
        }, outcome -> {
            deletable = outcome.remaining;
            String message = outcome.count + (outcome.count == 1 ? " source supprimée." : " sources supprimées.");
            int remaining = outcome.remaining.size();
            if (remaining > 0) message += " " + remaining + (remaining == 1 ? " source conservée." : " sources conservées.")
                    + " Un fichier a changé ou le stockage a refusé la suppression.";
            status.setText(message);
            new AlertDialog.Builder(host).setTitle("Suppression des sources").setMessage(message)
                    .setPositiveButton("Fermer", null).show();
            refresh();
        });
    }

    private void refresh() {
        review.setVisibility(result == null ? View.GONE : View.VISIBLE);
        original.setEnabled(result != null && !result.job.original().equals(result.job.result()));
        original.setSelected(showingOriginal);
        compressed.setEnabled(result != null);
        compressed.setSelected(result != null && !showingOriginal);
        play.setEnabled(preview.ready());
        fullscreen.setEnabled(preview.ready());
        play.setText(preview.isPlaying() ? "Pause" : "Lire");
        seek.setEnabled(preview.ready());
        confirm.setEnabled(played && !showingOriginal && preview.ready() && !confirmed && !reviewWorker.busy());
        delete.setEnabled(confirmed && !deletable.isEmpty() && !reviewWorker.busy());
        if (result != null) {
            long position = preview.currentTime();
            seek.setProgress((int) Math.min(seek.getMax(), position * seek.getMax() / Math.max(1, result.duration)));
            time.setText(MainActivity.format(position) + " / " + MainActivity.format(result.duration));
        }
    }

    void pause() {
        removeCallbacks(tick);
        preview.pause();
        refresh();
    }

    private void fullscreen() {
        if (fullscreenDialog != null) {
            fullscreenDialog.dismiss();
            return;
        }
        if (!preview.ready()) return;
        pause();
        Dialog dialog = new Dialog(host, android.R.style.Theme_Material_NoActionBar_Fullscreen);
        fullscreenDialog = dialog;
        LinearLayout content = host.column();
        content.setBackgroundColor(0xff080c13);
        int index = review.indexOfChild(player);
        review.removeView(player);
        preview.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1));
        fullscreen.setText("Revenir");
        content.addView(player, new LinearLayout.LayoutParams(-1, 0, 1));
        dialog.setContentView(content);
        dialog.setOnDismissListener(ignored -> {
            pause();
            content.removeView(player);
            preview.setLayoutParams(new LinearLayout.LayoutParams(-1, host.dp(216)));
            review.addView(player, index, host.full());
            fullscreen.setText("Plein écran");
            fullscreenDialog = null;
        });
        dialog.show();
    }

    private void clearResult() {
        reviewGeneration++;
        status.setText("");
        if (fullscreenDialog != null) fullscreenDialog.dismiss();
        pause();
        preview.close();
        result = null;
        deletable = List.of();
        played = confirmed = triedProxy = showingOriginal = false;
        refresh();
    }

    private <T> void reviewJob(String message, MainActivity.Job<T> task, java.util.function.Consumer<T> done) {
        if (reviewWorker.busy()) return;
        status.setText(message);
        long generation = reviewGeneration;
        reviewWorker.run(task, value -> {
            if (generation == reviewGeneration) {
                status.setText("");
                done.accept(value);
            }
            refresh();
        }, error -> {
            if (generation == reviewGeneration) {
                status.setText("");
                CompressionControls.showError(host, error.getLocalizedMessage());
            }
            refresh();
        });
        refresh();
    }

    void close() {
        removeCallbacks(updates);
        reviewWorker.close();
        clearResult();
    }
}
