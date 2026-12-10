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
import java.io.IOException;

final class CompressionPanel extends ScrollView {
    static final int PICK_VIDEO = 22;
    private static final int TEXT = 0xfff0f4fb;
    private static final int MUTED = 0xffb3bfd0;
    private final MainActivity host;
    private final VideoEngine engine;
    private final PreviewView preview;
    private final TextView name, comparison, time;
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
        LinearLayout content = host.column();
        content.setPadding(host.dp(12), host.dp(8), host.dp(12), host.dp(20));
        addView(content, new LayoutParams(-1, -2));

        LinearLayout actions = host.panel();
        actions.addView(host.button("Choisir une vidéo", false, this::pick), host.full());
        name = host.label("MP4 · AVI · WebM", 13, MUTED, false);
        actions.addView(name, host.full());
        compress = host.button("Compresser sans perte", true, this::compress);
        actions.addView(compress, host.full());
        comparison = host.label("", 14, TEXT, false);
        actions.addView(comparison, host.full());
        content.addView(actions, host.full());

        LinearLayout review = host.panel();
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
        pause();
        host.startJob("Import de la vidéo…", () -> host.importSource(uri, new File(host.getCacheDir(), "compression")), imported -> {
            close();
            source = imported;
            name.setText(source.name());
            comparison.setText("Original · " + Formatter.formatFileSize(host, source.file().length()));
            switchPreview(false, false);
        });
    }

    private void compress() {
        if (source == null || result != null) return;
        pause();
        host.startTrackedJob("Vérification de la vidéo…", progress ->
                engine.compressLosslessly(source, source.file().getParentFile(),
                        percent -> progress.update("Compression et vérification de l’image et du son…", percent)), produced -> {
            result = produced;
            String before = Formatter.formatFileSize(host, result.originalBytes());
            String after = Formatter.formatFileSize(host, result.resultBytes());
            if (result.savedSpace()) {
                int gain = (int) Math.round(100.0 * (result.originalBytes() - result.resultBytes()) / result.originalBytes());
                comparison.setText("Original · " + before + "\nRésultat · " + after + " · −" + gain
                        + " %\nImages, son et horodatages vérifiés");
                switchPreview(true, true);
            } else {
                comparison.setText("Aucun gain sans perte · " + before + "\nVidéo originale conservée");
                refresh();
            }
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
        host.startJob("Enregistrement du résultat…", () -> host.saveDownload(result.file(), basename + "-compresse" + suffix), uri -> {
            saved = true;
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
        compress.setEnabled(source != null && result == null);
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

    void close() {
        pause();
        preview.close();
        if (source != null) MainActivity.deleteTree(source.file().getParentFile());
        source = null;
        result = null;
        showingReduced = proxyAttempted = saved = false;
    }
}
