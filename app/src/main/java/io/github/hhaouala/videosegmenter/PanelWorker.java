package io.github.hhaouala.videosegmenter;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class PanelWorker {
    private final MainActivity host;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    final VideoEngine engine;
    private boolean busy, closed;

    PanelWorker(MainActivity host) {
        this.host = host;
        engine = new VideoEngine(host.getApplicationInfo().nativeLibraryDir);
    }

    boolean busy() { return busy; }

    <T> void run(MainActivity.Job<T> task, Consumer<T> success, Consumer<Exception> failure) {
        if (busy || closed) return;
        busy = true;
        executor.execute(() -> {
            try {
                T value = task.run();
                host.runOnUiThread(() -> {
                    busy = false;
                    if (!closed) success.accept(value);
                });
            } catch (Exception error) {
                host.runOnUiThread(() -> {
                    busy = false;
                    if (!closed) failure.accept(error);
                });
            }
        });
    }

    void close() {
        closed = true;
        engine.cancel();
        executor.shutdownNow();
    }
}
