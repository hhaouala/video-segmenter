package io.github.hhaouala.videosegmenter;

import android.app.AlertDialog;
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

    private record Item(Uri uri, String name, long time, String dateLabel) {}
    private record Fingerprint(Item item, byte[] digest) {}
    private record MergeAttempt(Result result, String incompatibleName) {}

    private static final class CopyIncompatible extends IOException {
        CopyIncompatible(String file) { super(file); }
    }
    private record Result(File output, Uri saved, byte[] digest, long duration,
                          List<Fingerprint> sources, String name) {}
    private record Deletion(int count, List<Fingerprint> remaining) {}

    private final MainActivity host;
    private final VideoEngine engine;
    private final ContentResolver resolver;
    private final LinearLayout list, review;
    private final PreviewView preview;
    private final SeekBar seek;
    private final TextView status, time;
    private final Button merge, play, confirm, delete;
    private List<Item> items = List.of();
    private List<Fingerprint> deletable = List.of();
    private Result result;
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
        preview = new PreviewView(host);
        preview.setContentDescription("Vidéo fusionnée");
        preview.setListener(new PreviewView.Listener() {
            @Override public void ready() { refresh(); }
            @Override public void failed() { previewFailed(); }
            @Override public void ended() { preview.pause(); refresh(); }
        });
        review.addView(preview, new LinearLayout.LayoutParams(-1, host.dp(216)));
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
        review.addView(seek, host.full());
        LinearLayout playback = host.row();
        time = host.label("", 12, AMBER, true);
        playback.addView(time, host.weight());
        play = host.button("Lire", false, this::togglePlayback);
        playback.addView(play);
        review.addView(playback);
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
            selected.sort(Comparator.comparingLong((Item item) -> item.time > 0 ? item.time : Long.MAX_VALUE)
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
        try (ParcelFileDescriptor file = resolver.openFileDescriptor(uri, "r")) {
            long birth = file == null ? 0 : storageCreationTime(file.getFd());
            if (birth > 0) return new Item(uri, name, birth, "Création");
        }
        try {
            Uri media = MediaStore.getMediaUri(host, uri);
            if (media != null) {
                try (Cursor index = resolver.query(media, new String[]{MediaStore.MediaColumns.DATE_ADDED}, null, null, null)) {
                    if (index != null && index.moveToFirst() && index.getLong(0) > 0) {
                        return new Item(uri, name, index.getLong(0) * 1000, "Ajout au stockage");
                    }
                }
            }
        } catch (IllegalArgumentException | SecurityException | UnsupportedOperationException ignored) {
            // Some document providers have no corresponding MediaStore row.
        }
        return new Item(uri, name, modified, modified > 0 ? "Dernière modification" : "Date indisponible · tri par nom");
    }

    private void merge() {
        if (items.size() < 2) return;
        pause();
        List<Item> ordered = items;
        host.startJob("Fusion en cours…", () -> {
            try {
                return new MergeAttempt(createMerge(ordered, false), null);
            } catch (CopyIncompatible error) {
                return new MergeAttempt(null, error.getMessage());
            }
        }, attempt -> {
            if (attempt.result != null) {
                showResult(attempt.result);
                return;
            }
            new AlertDialog.Builder(host).setTitle("Fusion compatible")
                    .setMessage("« " + attempt.incompatibleName + " » a des paramètres différents. "
                            + "Pour garder l’ordre choisi, les vidéos peuvent être converties en MP4 H.264 à 30 images/s. "
                            + "Les pistes audio sont converties en AAC stéréo.")
                    .setNegativeButton("Annuler", null)
                    .setPositiveButton("Convertir et fusionner", (dialog, button) ->
                            host.startJob("Conversion et fusion en cours…", () -> createMerge(ordered, true), this::showResult))
                    .show();
        });
    }

    private void showResult(Result produced) {
        clearResult();
        result = produced;
        deletable = produced.sources;
        status.setText(produced.name + " enregistré dans Téléchargements / Video Segmenter.");
        refresh();
        preview.open(produced.output, 0);
        post(() -> smoothScrollTo(0, review.getTop()));
    }

    private Result createMerge(List<Item> ordered, boolean normalize) throws Exception {
        File folder = Files.createTempDirectory(host.getCacheDir().toPath(), "merge-").toFile();
        boolean complete = false;
        try {
            ArrayList<File> parts = new ArrayList<>();
            ArrayList<Fingerprint> fingerprints = new ArrayList<>();
            ArrayList<VideoEngine.Source> imported = new ArrayList<>();
            VideoEngine.Source format = null;
            List<String> signature = List.of();
            for (int i = 0; i < ordered.size(); i++) {
                Item item = ordered.get(i);
                File inputFile = new File(folder, "input-" + i + VideoEngine.extension(item.name));
                byte[] digest;
                try (InputStream input = open(item.uri); OutputStream copy = Files.newOutputStream(inputFile.toPath())) {
                    digest = digest(input, copy);
                }
                VideoEngine.Source source = engine.probe(inputFile, item.name);
                if (format == null) format = source;
                Fingerprint fingerprint = new Fingerprint(item, digest);
                fingerprints.add(fingerprint);
                if (normalize) {
                    imported.add(source);
                    continue;
                }

                if (!source.video().codec().equals(format.video().codec())
                        || !source.audio().stream().map(VideoEngine.Track::codec).collect(java.util.stream.Collectors.toList())
                        .equals(format.audio().stream().map(VideoEngine.Track::codec).collect(java.util.stream.Collectors.toList()))) {
                    throw new CopyIncompatible(item.name);
                }
                File part = new File(folder, "part-" + i + format.extension().toLowerCase(java.util.Locale.ROOT));
                engine.mergePart(source, format, part);
                Files.delete(inputFile.toPath());
                List<String> partSignature = engine.mergeSignature(part);
                if (i == 0) signature = partSignature;
                else if (!partSignature.equals(signature)) throw new CopyIncompatible(item.name);
                parts.add(part);
            }
            int audioTracks = 0;
            if (normalize) {
                for (VideoEngine.Source clip : imported) audioTracks = Math.max(audioTracks, clip.audio().size());
                VideoEngine.MergeCanvas canvas = engine.mergeCanvas(format);
                for (int i = 0; i < imported.size(); i++) {
                    VideoEngine.Source clip = imported.get(i);
                    File part = new File(folder, "part-" + i + ".mp4");
                    engine.normalizeMergePart(clip, canvas, audioTracks, part);
                    Files.delete(clip.file().toPath());
                    parts.add(part);
                }
            }

            String originalExtension = format.extension();
            String extension = normalize ? ".mp4" : originalExtension;
            String name = format.name().substring(0, format.name().length() - originalExtension.length()) + "-fusion" + extension;
            File output = new File(folder, "fusion" + extension);
            engine.joinParts(folder, parts, normalize ? "mp4" : format.format(), output);
            VideoEngine.Source verified = normalize ? engine.probe(output, name) : engine.verifyExport(format, output);
            if (normalize && (!"h264".equals(verified.video().codec()) || verified.audio().size() != audioTracks
                    || verified.audio().stream().anyMatch(track -> !"aac".equals(track.codec())))) {
                throw new IOException("Les pistes attendues sont absentes du fichier fusionné.");
            }
            for (File part : parts) Files.delete(part.toPath());
            byte[] fingerprint;
            try (InputStream input = Files.newInputStream(output.toPath())) { fingerprint = digest(input, null); }
            Uri saved = host.saveDownload(output, name);
            complete = true;
            return new Result(output, saved, fingerprint, verified.duration(), fingerprints, name);
        } finally {
            if (!complete) MainActivity.deleteTree(folder);
        }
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

    private void clearResult() {
        pause();
        preview.close();
        if (result != null) MainActivity.deleteTree(result.output.getParentFile());
        result = null;
        deletable = List.of();
        played = confirmed = triedProxy = false;
    }

    void close() { clearResult(); }
}
