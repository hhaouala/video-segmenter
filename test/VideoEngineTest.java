package io.github.hhaouala.videosegmenter;

import java.io.File;
import java.io.IOException;
import java.util.List;

public final class VideoEngineTest {
    public static void main(String[] args) throws Exception {
        File folder = new File(args[0]);
        VideoEngine engine = new VideoEngine(folder.getAbsolutePath());
        VideoEngine.Source source = new VideoEngine.Source(
                "test.mp4", new File(folder, "test.mp4"), ".mp4", 6000, 0,
                new VideoEngine.Track(0, "h264", "yuv420p"),
                List.of(new VideoEngine.Track(1, "aac", ""), new VideoEngine.Track(2, "aac", "")));
        VideoEngine.Timeline timeline = engine.index(source);
        List<VideoEngine.Range> requested = List.of(new VideoEngine.Range(4119, 4879), new VideoEngine.Range(251, 719));
        List<VideoEngine.Range> aligned = VideoEngine.plan(source, timeline, requested, false);
        if (!aligned.equals(List.of(new VideoEngine.Range(4000, 5000), new VideoEngine.Range(0, 1000)))) {
            throw new AssertionError(aligned);
        }
        engine.copy(source, timeline, aligned, folder, new File(folder, "copy.mp4"));
        engine.exact(source, VideoEngine.plan(source, timeline, requested, true), new File(folder, "exact.mp4"));
        try {
            VideoEngine.plan(source, timeline, List.of(new VideoEngine.Range(5, 15)), true);
            throw new AssertionError("Un segment vide devrait être refusé.");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("aucune image")) throw expected;
        }

        VideoEngine.Source webm = new VideoEngine.Source(
                "test.webm", new File(folder, "test.webm"), ".webm", 4008, -7000,
                new VideoEngine.Track(0, "vp9", "yuv420p"),
                List.of(new VideoEngine.Track(1, "opus", "")));
        VideoEngine.Timeline webmIndex = engine.index(webm);
        List<VideoEngine.Range> webmParts = VideoEngine.plan(webm, webmIndex,
                List.of(new VideoEngine.Range(1900, 2850), new VideoEngine.Range(170, 730)), false);
        File webmFolder = new File(folder, "webm-work");
        if (!webmFolder.mkdir()) throw new IOException("Impossible de créer le dossier WebM.");
        engine.copy(webm, webmIndex, webmParts, webmFolder, new File(folder, "copy.webm"));
    }
}
