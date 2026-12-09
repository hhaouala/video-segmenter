package io.github.hhaouala.videosegmenter;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.widget.FrameLayout;
import java.io.File;
import java.io.IOException;

final class PreviewView extends FrameLayout implements TextureView.SurfaceTextureListener {
    interface Listener {
        void ready();
        void failed();
        void ended();
    }

    private final TextureView texture;
    private Listener listener;
    private MediaPlayer player;
    private Surface surface;
    private File file;
    private long position;
    private long inFlight;
    private boolean ready;
    private boolean seeking;
    private boolean playWhenReady;
    private int videoWidth;
    private int videoHeight;

    PreviewView(Context context) {
        super(context);
        setBackgroundColor(0xff080c13);
        texture = new TextureView(context);
        texture.setSurfaceTextureListener(this);
        texture.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(texture, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER));
    }

    void setListener(Listener value) { listener = value; }

    void open(File value, long start) {
        file = value;
        position = start;
        if (surface != null) prepare();
    }

    private void prepare() {
        releasePlayer();
        if (file == null || surface == null) return;
        MediaPlayer loading = new MediaPlayer();
        player = loading;
        loading.setOnPreparedListener(current -> {
            if (player != current) return;
            ready = true;
            if (position > 0) issueSeek();
            else startIfRequested();
            listener.ready();
        });
        loading.setOnVideoSizeChangedListener((current, width, height) -> {
            if (current == player) {
                videoWidth = width;
                videoHeight = height;
                fit(getWidth(), getHeight());
            }
        });
        loading.setOnSeekCompleteListener(current -> {
            if (current != player) return;
            seeking = false;
            if (position != inFlight) issueSeek();
            else startIfRequested();
        });
        loading.setOnCompletionListener(current -> {
            if (current == player) {
                playWhenReady = false;
                listener.ended();
            }
        });
        loading.setOnErrorListener((current, what, extra) -> {
            if (current == player) {
                releasePlayer();
                post(listener::failed);
            }
            return true;
        });
        try {
            loading.setSurface(surface);
            loading.setDataSource(file.getAbsolutePath());
            loading.prepareAsync();
        } catch (IOException | RuntimeException error) {
            releasePlayer();
            post(listener::failed);
        }
    }

    boolean ready() { return ready; }
    boolean isPlaying() { return ready && (playWhenReady || player.isPlaying()); }
    boolean isSeeking() { return seeking; }
    long currentTime() { return ready && !seeking ? player.getCurrentPosition() : position; }

    void seek(long value) {
        position = value;
        if (ready && !seeking) issueSeek();
    }

    private void issueSeek() {
        long max = Math.max(0, player.getDuration() - 1L);
        inFlight = position;
        seeking = true;
        player.seekTo(Math.min(position, max), MediaPlayer.SEEK_CLOSEST);
    }

    void play() {
        if (!ready) return;
        playWhenReady = true;
        startIfRequested();
    }

    private void startIfRequested() {
        if (playWhenReady && ready && !seeking && !player.isPlaying()) player.start();
    }

    void pause() {
        playWhenReady = false;
        if (ready && player.isPlaying()) player.pause();
    }

    void close() {
        file = null;
        releasePlayer();
    }

    private void releasePlayer() {
        if (player != null) player.release();
        player = null;
        ready = seeking = playWhenReady = false;
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture available, int width, int height) {
        surface = new Surface(available);
        if (file != null) prepare();
    }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture destroyed) {
        if (ready) position = currentTime();
        releasePlayer();
        if (surface != null) surface.release();
        surface = null;
        return true;
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture ignored, int width, int height) {}
    @Override public void onSurfaceTextureUpdated(SurfaceTexture ignored) {}

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        fit(width, height);
    }

    private void fit(int width, int height) {
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return;
        float ratio = Math.min(width / (float) videoWidth, height / (float) videoHeight);
        int targetWidth = Math.round(videoWidth * ratio);
        int targetHeight = Math.round(videoHeight * ratio);
        LayoutParams current = (LayoutParams) texture.getLayoutParams();
        if (current.width != targetWidth || current.height != targetHeight) {
            texture.setLayoutParams(new LayoutParams(targetWidth, targetHeight, Gravity.CENTER));
        }
    }
}
