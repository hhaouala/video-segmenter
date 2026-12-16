package io.github.hhaouala.videosegmenter;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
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
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;

final class MergePanel extends ScrollView {
    static final int PICK_VIDEOS = 21;
    private static final int TEXT = 0xfff0f4fb;
    private static final int MUTED = 0xffb3bfd0;
    private static final int AMBER = 0xffffb84f;

    static { System.loadLibrary("storagedate"); }
    private static native long storageCreationTime(int fd);

    private record Item(Uri uri, String name, long time, String dateLabel, String batch) {}
    private record Fingerprint(Item item, byte[] digest) {}
    private record Prepared(File folder, MergePlanner.Plan plan, List<Fingerprint> sources) {}
    private record Result(File output, Uri saved, byte[] digest, long duration,
                          List<Fingerprint> sources, String name, long beforeBytes, long savedBytes) {}
    private record Deletion(int count, List<Fingerprint> remaining) {}

    private final MainActivity host;
    private final VideoEngine engine;
    private final ContentResolver resolver;
    private final LinearLayout list, review, player;
    private final PreviewView preview;
    private final SeekBar seek;
    private final TextView status, time;
    private final Button merge, play, fullscreen, confirm, delete;
    private List<Item> items = List.of();
    private List<Fingerprint> deletable = List.of();
    private Result result;
    private Dialog fullscreenDialog;
    private Prepared pendingPreparation;
    private boolean played, confirmed, triedProxy;

    MergePanel(MainActivity host, VideoEngine engine) {
        super(host);
        this.host = host;
        this.engine = engine;
        resolver = host.getContentResolver();
        LinearLayout content = host.column();
        content.setPadding(host.dp(12), host.dp(8), host.dp(12), host.dp(20));
        addView(content, new LayoutParams(-1, -2));

        LinearLayout selection = host.panel();
        selection.addView(host.button("Choisir des vidéos", false, this::pick));
        list = host.column();
        selection.addView(list, host.full());
        merge = host.button("Fusionner", true, this::merge);
        selection.addView(merge, host.full());
        content.addView(selection, host.full());
        status = host.label("", 13, MUTED, false);
        content.addView(status, host.full());

        review = host.panel();
        review.addView(host.label("Aperçu de la fusion", 16, TEXT, false));
        player = host.column();
        review.addView(player, host.full());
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
        host.startJob("Lecture des dates du stockage…", () -> {
            ArrayList<Item> selected = new ArrayList<>();
            for (Uri uri : uris) selected.add(readItem(uri));
            java.util.Map<String, Long> batchTimes = new java.util.HashMap<>();
            for (Item item : selected) {
                if (!item.batch.isEmpty()) batchTimes.merge(item.batch, storageTime(item), Math::min);
            }
            selected.sort(Comparator.comparingLong((Item item) -> batchTimes.getOrDefault(item.batch, storageTime(item)))
                    .thenComparing(Item::batch)
                    .thenComparingLong(item -> item.batch.isEmpty() ? Long.MAX_VALUE : SegmentExports.number(item.name))
                    .thenComparing(Item::name, String.CASE_INSENSITIVE_ORDER).thenComparing(item -> item.uri.toString()));
            return selected;
        }, selected -> {
            clearResult();
            items = selected;
            status.setText("");
            list.removeAllViews();
            for (int i = 0; i < selected.size(); i++) {
                Item item = selected.get(i);
                list.addView(host.label((i + 1) + ". " + item.name, 14, TEXT, false));
                String date = item.time > 0 ? DateFormat.getDateFormat(host).format(new Date(item.time)) + " "
                        + DateFormat.getTimeFormat(host).format(new Date(item.time)) : "";
                TextView subtitle = host.label(item.dateLabel + (date.isEmpty() ? "" : " · " + date), 12, MUTED, false);
                subtitle.setPadding(0, 0, 0, host.dp(10));
                list.addView(subtitle);
            }
            if (selected.size() < 2) status.setText("Sélectionnez au moins deux vidéos.");
            refresh();
        });
    }

    private static long storageTime(Item item) { return item.time > 0 ? item.time : Long.MAX_VALUE; }

    private Item readItem(Uri uri) throws Exception {
        String name;
        long modified;
        try (Cursor metadata = resolver.query(uri, new String[]{
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_LAST_MODIFIED},
                null, null, null)) {
            if (metadata == null || !metadata.moveToFirst() || metadata.isNull(0)) {
                throw new IOException("Un fichier sélectionné est indisponible.");
            }
            name = metadata.getString(0).replace('/', '_').replace('\\', '_');
            modified = metadata.isNull(1) ? 0 : metadata.getLong(1);
        }
        VideoEngine.extension(name);
        long dateAdded = 0;
        String batch = DocumentsContract.isDocumentUri(host, uri)
                ? SegmentExports.batchInPath(DocumentsContract.getDocumentId(uri)) : "";
        try {
            Uri media = MediaStore.AUTHORITY.equals(uri.getAuthority()) ? uri : MediaStore.getMediaUri(host, uri);
            if (media != null) {
                try (Cursor index = resolver.query(media, new String[]{MediaStore.MediaColumns.DATE_ADDED,
                        MediaStore.MediaColumns.RELATIVE_PATH}, null, null, null)) {
                    if (index != null && index.moveToFirst()) {
                        dateAdded = index.getLong(0) * 1000;
                        if (batch.isEmpty()) batch = SegmentExports.batchInPath(index.getString(1));
                    }
                }
            }
        } catch (IllegalArgumentException | SecurityException | UnsupportedOperationException ignored) {
            // Some document providers have no corresponding MediaStore row.
        }
        long time;
        String dateLabel;
        try (ParcelFileDescriptor file = resolver.openFileDescriptor(uri, "r")) {
            time = file == null ? 0 : storageCreationTime(file.getFd());
        }
        if (time > 0) dateLabel = "Création";
        else if (dateAdded > 0) {
            time = dateAdded;
            dateLabel = "Ajout au stockage";
        } else {
            time = modified;
            dateLabel = modified > 0 ? "Dernière modification" : "Date indisponible · tri par nom";
        }
        if (!batch.isEmpty()) dateLabel = "Séquence du lot";
        return new Item(uri, name, time, dateLabel, batch);
    }

    private void merge() {
        if (items.size() < 2) return;
        pause();
        List<Item> ordered = items;
        host.startTrackedJob("Analyse des pistes…", progress -> prepare(ordered, progress), prepared -> {
            MergePlanner.Plan plan = prepared.plan;
            if (plan.conversionCount() == 0) {
                export(prepared);
                return;
            }
            pendingPreparation = prepared;
            new AlertDialog.Builder(host).setTitle("Fusion compatible")
                    .setMessage(plan.videoConversions() + " vidéo(s) à réencoder · "
                            + plan.audioOnlyConversions() + " segment(s) avec audio à adapter · "
                            + (ordered.size() - plan.conversionCount()) + " segment(s) à copier.\n\n"
                            + "Fichier de sortie " + plan.extension())
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Convertir et fusionner", (dialog, button) -> {
                        pendingPreparation = null;
                        export(prepared);
                    })
                    .setOnDismissListener(dialog -> {
                        if (pendingPreparation == prepared) {
                            pendingPreparation = null;
                            MainActivity.deleteTree(prepared.folder);
                        }
                    })
                    .show();
        });
    }

    private void showResult(Result produced) {
        clearResult();
        result = produced;
        deletable = produced.sources;
        String size = android.text.format.Formatter.formatFileSize(host, produced.savedBytes);
        String compression = produced.savedBytes < produced.beforeBytes
                ? android.text.format.Formatter.formatFileSize(host, produced.beforeBytes) + " → " + size + " · image et son vérifiés"
                : size + " · aucun gain sans perte";
        status.setText(produced.name + " enregistré dans Téléchargements / Video Segmenter.\n" + compression);
        refresh();
        preview.open(produced.output, 0);
        post(() -> smoothScrollTo(0, review.getTop()));
    }

    private Prepared prepare(List<Item> ordered, MainActivity.JobProgress progress) throws Exception {
        File folder = Files.createTempDirectory(host.getCacheDir().toPath(), "merge-").toFile();
        boolean complete = false;
        try {
            ArrayList<Fingerprint> sources = new ArrayList<>();
            ArrayList<MergePlanner.Clip> clips = new ArrayList<>();
            int total = ordered.size();
            for (int i = 0; i < total; i++) {
                progress.update("Import et analyse des pistes · " + i + " / " + total, 100 * i / total);
                Item item = ordered.get(i);
                File inputFile = new File(folder, "input-" + i + VideoEngine.extension(item.name));
                byte[] fingerprint;
                try (InputStream input = open(item.uri); OutputStream copy = Files.newOutputStream(inputFile.toPath())) {
                    fingerprint = digest(input, copy);
                }
                sources.add(new Fingerprint(item, fingerprint));
                clips.add(engine.probeMerge(inputFile, item.name));
            }
            engine.checkCancelled();
            MergePlanner.Plan plan = MergePlanner.plan(clips);
            complete = true;
            return new Prepared(folder, plan, sources);
        } finally {
            if (!complete) MainActivity.deleteTree(folder);
        }
    }

    private void export(Prepared prepared) {
        host.startTrackedJob("Préparation des segments…", progress -> createMerge(prepared, progress), this::showResult);
    }

    private Result createMerge(Prepared prepared, MainActivity.JobProgress progress) throws Exception {
        boolean complete = false;
        File folder = prepared.folder;
        MergePlanner.Plan plan = prepared.plan;
        try {
            List<File> parts = prepareParts(prepared, progress);
            VideoEngine.Source first = plan.parts().get(0).clip().source();
            String name = first.name().substring(0, first.name().length() - first.extension().length())
                    + "-fusion" + plan.extension();
            File output = new File(folder, "fusion" + plan.extension());
            long expectedDuration = plan.parts().stream().mapToLong(part -> part.clip().source().duration()).sum();
            progress.update("Assemblage des segments…", 80);
            engine.joinParts(folder, parts, plan.container(), output, milliseconds -> {
                int percent = 80 + (int) Math.min(10, 10.0 * Math.max(0, milliseconds) / expectedDuration);
                progress.update("Assemblage des segments…", percent);
            });
            VideoEngine.Source verified = engine.probe(output, name);
            if (!plan.videoCodec().equals(verified.video().codec()) || verified.audio().size() != plan.audio().size()) {
                throw new IOException("Les pistes attendues sont absentes du fichier fusionné.");
            }
            for (int i = 0; i < verified.audio().size(); i++) {
                if (!verified.audio().get(i).codec().equals(plan.audio().get(i).codec())) {
                    throw new IOException("Le codec audio attendu est absent du fichier fusionné.");
                }
            }
            for (File part : parts) Files.delete(part.toPath());
            progress.update("Compression sans perte et vérification…", 90);
            VideoEngine.Compression compression = engine.compressLosslessly(verified, folder,
                    value -> progress.update("Compression sans perte et vérification · " + value + " %", 90 + value * 8 / 100));
            File finalFile = compression.file();
            if (compression.savedSpace()) Files.delete(output.toPath());
            progress.update("Enregistrement…", 99);
            byte[] fingerprint;
            try (InputStream input = Files.newInputStream(finalFile.toPath())) { fingerprint = digest(input, null); }
            Uri saved = host.saveDownload(finalFile, name);
            progress.update("Fusion terminée", 100);
            complete = true;
            return new Result(finalFile, saved, fingerprint, verified.duration(), prepared.sources, name,
                    compression.originalBytes(), compression.resultBytes());
        } finally {
            if (!complete) MainActivity.deleteTree(folder);
        }
    }

    private List<File> prepareParts(Prepared prepared, MainActivity.JobProgress progress) throws Exception {
        MergePlanner.Plan plan = prepared.plan;
        int workers = Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        ExecutorCompletionService<Void> tasks = new ExecutorCompletionService<>(pool);
        ArrayList<File> files = new ArrayList<>();
        long[] durations = plan.parts().stream().mapToLong(part -> part.clip().source().duration()).toArray();
        long totalDuration = Arrays.stream(durations).sum();
        long[] processed = new long[durations.length];
        int[] completed = {0, 0};
        boolean success = false;
        try {
            progress.update("Préparation des segments · 0 / " + durations.length, 0);
            for (int i = 0; i < durations.length; i++) {
                final int index = i;
                MergePlanner.Part part = plan.parts().get(i);
                File output = new File(prepared.folder, "part-" + i + plan.extension().toLowerCase(java.util.Locale.ROOT));
                files.add(output);
                tasks.submit(() -> {
                    engine.prepareMergePart(plan, part, output, milliseconds -> {
                        synchronized (processed) {
                            processed[index] = Math.min(durations[index], Math.max(processed[index], milliseconds));
                            reportPreparation(progress, processed, completed, plan.conversionCount(), totalDuration);
                        }
                    });
                    Files.delete(part.clip().source().file().toPath());
                    synchronized (processed) {
                        processed[index] = durations[index];
                        completed[0]++;
                        if (part.converts()) completed[1]++;
                        reportPreparation(progress, processed, completed, plan.conversionCount(), totalDuration);
                    }
                    return null;
                });
            }
            for (int i = 0; i < durations.length; i++) tasks.take().get();
            success = true;
            return files;
        } catch (ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw error;
        } finally {
            if (!success) engine.cancel();
            pool.shutdownNow();
            boolean interrupted = false;
            while (!pool.isTerminated()) {
                try { pool.awaitTermination(1, TimeUnit.SECONDS); }
                catch (InterruptedException error) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void reportPreparation(MainActivity.JobProgress progress, long[] processed,
                                   int[] completed, int conversions, long totalDuration) {
        int percent = (int) (80.0 * Arrays.stream(processed).sum() / Math.max(1, totalDuration));
        String text = "Segments prêts · " + completed[0] + " / " + processed.length;
        if (conversions > 0) text += "\nConversions terminées · " + completed[1] + " / " + conversions;
        progress.update(text, percent);
    }

    private InputStream open(Uri uri) throws IOException {
        InputStream input = resolver.openInputStream(uri);
        if (input == null) throw new IOException("Un fichier n’est plus disponible.");
        return input;
    }

    private byte[] digest(InputStream input, OutputStream output) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[128 * 1024];
        int length;
        while ((length = input.read(buffer)) != -1) {
            engine.checkCancelled();
            hash.update(buffer, 0, length);
            if (output != null) output.write(buffer, 0, length);
        }
        return hash.digest();
    }

    private void previewFailed() {
        if (result == null) return;
        if (triedProxy) {
            status.setText("Aperçu indisponible. Les sources sont conservées.");
            refresh();
            return;
        }
        triedProxy = true;
        host.startJob("Préparation de l’aperçu…", () -> {
            File proxy = new File(result.output.getParentFile(), "apercu.mp4");
            engine.preview(engine.probe(result.output, result.output.getName()), proxy);
            return proxy;
        }, proxy -> preview.open(proxy, 0));
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (preview.ready() && !preview.isSeeking() && preview.currentTime() > 0) played = true;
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
        if (!played || !preview.ready() || result == null) return;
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
        List<Fingerprint> selected = deletable;
        host.startJob("Vérification et suppression des sources…", () -> {
            try (InputStream exported = open(validated.saved)) {
                if (!Arrays.equals(digest(exported, null), validated.digest)) {
                    throw new IOException("Le fichier fusionné a changé ou n’est plus lisible. Les sources sont conservées.");
                }
            }
            ArrayList<Fingerprint> remaining = new ArrayList<>();
            int deleted = 0;
            for (Fingerprint fingerprint : selected) {
                try {
                    byte[] current;
                    try (InputStream original = open(fingerprint.item.uri)) { current = digest(original, null); }
                    if (Arrays.equals(current, fingerprint.digest)
                            && DocumentsContract.deleteDocument(resolver, fingerprint.item.uri)) {
                        deleted++;
                    } else remaining.add(fingerprint);
                } catch (Exception error) {
                    remaining.add(fingerprint);
                }
            }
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
        merge.setEnabled(items.size() >= 2);
        review.setVisibility(result == null ? View.GONE : View.VISIBLE);
        play.setEnabled(preview.ready());
        fullscreen.setEnabled(preview.ready());
        play.setText(preview.isPlaying() ? "Pause" : "Lire");
        seek.setEnabled(preview.ready());
        confirm.setEnabled(played && preview.ready() && !confirmed);
        delete.setEnabled(confirmed && !deletable.isEmpty());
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
        if (fullscreenDialog != null) fullscreenDialog.dismiss();
        pause();
        preview.close();
        if (result != null) MainActivity.deleteTree(result.output.getParentFile());
        result = null;
        deletable = List.of();
        played = confirmed = triedProxy = false;
    }

    void close() {
        clearResult();
        if (pendingPreparation != null) {
            MainActivity.deleteTree(pendingPreparation.folder);
            pendingPreparation = null;
        }
    }
}
