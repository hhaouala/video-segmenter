package io.github.hhaouala.videosegmenter;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;

final class VideoDownloads {
    static final String DIRECTORY = "Download/Video Segmenter";

    static Uri save(ContentResolver resolver, File output, String name, String path, VideoEngine engine) throws Exception {
        Uri uri = reserve(resolver, name, path);
        try {
            write(resolver, uri, output, engine, null);
            publish(resolver, uri);
            return uri;
        } catch (Exception error) {
            resolver.delete(uri, null, null);
            throw error;
        }
    }

    static Uri reserve(ContentResolver resolver, String name, String path) throws IOException {
        ContentValues metadata = new ContentValues();
        metadata.put(MediaStore.Downloads.DISPLAY_NAME, name);
        metadata.put(MediaStore.Downloads.MIME_TYPE, mime(name));
        metadata.put(MediaStore.Downloads.RELATIVE_PATH, path);
        metadata.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, metadata);
        if (uri == null) throw new IOException("Impossible d’enregistrer la vidéo dans Téléchargements.");
        return uri;
    }

    static void write(ContentResolver resolver, Uri uri, File file, VideoEngine engine, MessageDigest digest)
            throws Exception {
        write(resolver, uri, file, engine, digest, null);
    }

    static void write(ContentResolver resolver, Uri uri, File file, VideoEngine engine, MessageDigest digest,
                      java.util.function.LongConsumer progress) throws Exception {
        long written = 0;
        try (InputStream input = Files.newInputStream(file.toPath());
             OutputStream output = resolver.openOutputStream(uri, "wt")) {
            if (output == null) throw new IOException("Le fichier de destination est indisponible.");
            byte[] buffer = new byte[128 * 1024];
            int length;
            while ((length = input.read(buffer)) != -1) {
                engine.awaitRunning();
                output.write(buffer, 0, length);
                if (digest != null) digest.update(buffer, 0, length);
                written += length;
                if (progress != null) progress.accept(written);
            }
        }
        engine.awaitRunning();
    }

    static int pending(ContentResolver resolver, Uri uri) {
        try (Cursor row = resolver.query(uri, new String[]{MediaStore.Downloads.IS_PENDING}, null, null, null)) {
            return row != null && row.moveToFirst() ? row.getInt(0) : -1;
        } catch (IllegalArgumentException | SecurityException unavailable) {
            return -1;
        }
    }

    static void publish(ContentResolver resolver, Uri uri) throws IOException {
        ContentValues metadata = new ContentValues();
        metadata.put(MediaStore.Downloads.IS_PENDING, 0);
        if (resolver.update(uri, metadata, null, null) != 1) {
            throw new IOException("Impossible de finaliser la vidéo dans Téléchargements.");
        }
    }

    static String mime(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".avi")) return "video/x-msvideo";
        return "video/mp4";
    }

    private VideoDownloads() {}
}
