package io.github.hhaouala.videosegmenter;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

final class MergeProcessing {



    record Segment(Uri uri, String name, long time, String dateLabel, String batch) {}
    record Prepared(File folder, MergePlanner.Plan plan, List<CompressionQueue.MergeSource> sources) {}

    private final Context context;
    private final ContentResolver resolver;
    private final VideoEngine engine;

    MergeProcessing(Context context, VideoEngine engine) {
        this.context = context;
        this.resolver = context.getContentResolver();
        this.engine = engine;
    }

    List<Segment> readSegments(List<Uri> uris) throws Exception {
        ArrayList<Segment> selected = new ArrayList<>();
        for (Uri uri : uris) {
            engine.awaitRunning();
            selected.add(readSegment(uri));
        }
        java.util.Map<String, Long> batchTimes = new java.util.HashMap<>();
        for (Segment segment : selected) {
            if (!segment.batch.isEmpty()) batchTimes.merge(segment.batch, storageTime(segment), Math::min);
        }
        selected.sort(Comparator.comparingLong((Segment segment) -> batchTimes.getOrDefault(segment.batch, storageTime(segment)))
                .thenComparing(Segment::batch)
                .thenComparingLong(segment -> segment.batch.isEmpty() ? Long.MAX_VALUE : SegmentExports.number(segment.name))
                .thenComparing(Segment::name, String.CASE_INSENSITIVE_ORDER).thenComparing(segment -> segment.uri.toString()));
        return List.copyOf(selected);
    }

    private static long storageTime(Segment item) { return item.time > 0 ? item.time : Long.MAX_VALUE; }

    private Segment readSegment(Uri uri) throws Exception {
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
        String batch = DocumentsContract.isDocumentUri(context, uri)
                ? SegmentExports.batchInPath(DocumentsContract.getDocumentId(uri)) : "";
        try {
            Uri media = MediaStore.AUTHORITY.equals(uri.getAuthority()) ? uri : MediaStore.getMediaUri(context, uri);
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
            time = file == null ? 0 : MergePanel.storageCreationTime(file.getFd());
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
        return new Segment(uri, name, time, dateLabel, batch);
    }

    Prepared prepare(File folder, List<Segment> ordered, MainActivity.JobProgress progress) throws Exception {
        boolean complete = false;
        try {
            ArrayList<CompressionQueue.MergeSource> sources = new ArrayList<>();
            ArrayList<MergePlanner.Clip> clips = new ArrayList<>();
            int total = ordered.size();
            for (int i = 0; i < total; i++) {
                engine.awaitRunning();
                progress.update("Import et analyse des pistes · " + i + " / " + total, 25 * i / total);
                Segment item = ordered.get(i);
                File inputFile = new File(folder, "input-" + i + VideoEngine.extension(item.name));
                byte[] fingerprint;
                try (InputStream input = open(item.uri); OutputStream copy = Files.newOutputStream(inputFile.toPath())) {
                    fingerprint = digest(input, copy);
                }
                sources.add(new CompressionQueue.MergeSource(item.uri, java.util.HexFormat.of().formatHex(fingerprint)));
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

    VideoEngine.Source assemble(Prepared prepared, File destination, MainActivity.JobProgress progress) throws Exception {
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
            engine.awaitRunning();
            File finalFile = new File(destination, output.getName());
            Files.move(output.toPath(), finalFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            progress.update("Fusion assemblée", 100);
            return new VideoEngine.Source(verified.name(), finalFile, verified.extension(), verified.duration(),
                    verified.offsetUs(), verified.video(), verified.audio());
        } finally {
            MainActivity.deleteTree(folder);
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
            progress.update("Préparation des segments · 0 / " + durations.length, 25);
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
        int percent = 25 + (int) (55.0 * Arrays.stream(processed).sum() / Math.max(1, totalDuration));
        String text = "Segments prêts · " + completed[0] + " / " + processed.length;
        if (conversions > 0) text += "\nConversions terminées · " + completed[1] + " / " + conversions;
        progress.update(text, percent);
    }

    InputStream open(Uri uri) throws IOException {
        InputStream input = resolver.openInputStream(uri);
        if (input == null) throw new IOException("Un fichier n’est plus disponible.");
        return input;
    }

    byte[] digest(InputStream input, OutputStream output) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[128 * 1024];
        int length;
        while ((length = input.read(buffer)) != -1) {
            engine.awaitRunning();
            hash.update(buffer, 0, length);
            if (output != null) output.write(buffer, 0, length);
        }
        return hash.digest();
    }

}
