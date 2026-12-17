package io.github.hhaouala.videosegmenter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.function.LongConsumer;

final class ExportCuts {
    enum Mode {
        COPY("Sans réencodage · Images clés"),
        STRICT("Précis à l’image sans réencodage"),
        ENCODE("Précis à l’image avec réencodage");

        final String label;
        Mode(String label) { this.label = label; }
    }

    static final class Incompatible extends IOException {
        Incompatible(String explanation) { super(explanation); }
    }

    static List<VideoEngine.Range> plan(VideoEngine.Source source, VideoEngine.Timeline timeline,
                                        List<VideoEngine.Range> requested, Mode mode) throws IOException {
        List<VideoEngine.Range> planned = VideoEngine.plan(source, timeline, requested, mode == Mode.ENCODE);
        if (mode == Mode.STRICT) {
            for (int i = 0; i < planned.size(); i++) {
                VideoEngine.Range original = requested.get(i);
                VideoEngine.Range possible = planned.get(i);
                if (!possible.equals(original)) {
                    String bounds = original.start() != possible.start() && original.end() != possible.end()
                            ? "Le début et la fin doivent" : original.start() != possible.start() ? "Le début doit" : "La fin doit";
                    throw new Incompatible("Segment " + (i + 1) + ". " + bounds
                            + " coïncider avec une image clé ou la fin de la vidéo.");
                }
            }
        }
        return List.copyOf(planned);
    }

    record Suggestions(List<Long> starts, List<Long> ends) {}

    static List<Suggestions> suggest(VideoEngine.Timeline timeline, List<VideoEngine.Range> requested) {
        List<Long> keys = timeline.keys().stream().map(VideoEngine.Mark::ms).toList();
        if (keys.size() < 2) return List.of();
        List<Long> starts = keys.subList(0, keys.size() - 1);
        return requested.stream().map(range -> new Suggestions(neighbours(starts, range.start()),
                neighbours(keys, range.end()))).toList();
    }

    private static List<Long> neighbours(List<Long> times, long requested) {
        int position = java.util.Collections.binarySearch(times, requested);
        int next = position >= 0 ? position + 1 : -position - 1;
        int previous = position >= 0 ? position - 1 : next - 1;
        ArrayList<Long> choices = new ArrayList<>(2);
        if (previous >= 0) choices.add(times.get(previous));
        if (next < times.size()) choices.add(times.get(next));
        return List.copyOf(choices);
    }

    record Fingerprint(long count, byte[] hash) {}

    private static final class Window {
        final long start, end;
        final MessageDigest digest = sha256();
        long count;

        Window(long start, long end) {
            this.start = start;
            this.end = end;
        }

        void add(String hash) {
            digest.update(hash.getBytes(StandardCharsets.US_ASCII));
            count++;
        }

        Fingerprint result() { return new Fingerprint(count, digest.digest()); }
    }

    static List<Fingerprint> reference(VideoEngine engine, VideoEngine.Source source, VideoEngine.Timeline timeline,
                                       List<VideoEngine.Range> ranges, LongConsumer progress) throws Exception {
        HashMap<Long, Long> keyTimes = new HashMap<>();
        for (VideoEngine.Mark key : timeline.keys()) {
            keyTimes.put(key.ms(), key.us() < 0 ? Long.MAX_VALUE : key.us());
        }
        List<Window> windows = ranges.stream().map(range -> new Window(keyTimes.get(range.start()), keyTimes.get(range.end())))
                .toList();
        List<Window> byStart = windows.stream().sorted(Comparator.comparingLong(window -> window.start)).toList();
        List<Window> open = new ArrayList<>();
        int[] next = {0};
        engine.videoFrameHashes(source, progress, (time, hash) -> {
            while (next[0] < byStart.size() && byStart.get(next[0]).start <= time) open.add(byStart.get(next[0]++));
            open.removeIf(window -> window.end <= time);
            for (Window window : open) window.add(hash);
        });
        if (windows.stream().anyMatch(window -> window.count == 0)) throw new Incompatible("Un segment ne contient aucune image.");
        return windows.stream().map(Window::result).toList();
    }

    static void verify(VideoEngine engine, VideoEngine.Source output, List<Fingerprint> expected,
                       LongConsumer progress) throws Exception {
        Window[] current = {new Window(0, 0)};
        int[] index = {0};
        boolean[] mismatch = {false};
        engine.videoFrameHashes(output, progress, (time, hash) -> {
            if (index[0] == expected.size()) {
                mismatch[0] = true;
                return;
            }
            Window window = current[0];
            window.add(hash);
            Fingerprint ref = expected.get(index[0]);
            if (window.count == ref.count) {
                if (!Arrays.equals(window.digest.digest(), ref.hash)) mismatch[0] = true;
                index[0]++;
                current[0] = new Window(0, 0);
            }
        });
        if (mismatch[0] || index[0] != expected.size()) {
            throw new Incompatible("Les images exportées diffèrent de la sélection. Essayez d’autres images clés ou le mode avec réencodage.");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    private ExportCuts() {}
}
