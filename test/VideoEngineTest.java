package io.github.hhaouala.videosegmenter;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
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

        VideoEngine.Source longVideo = new VideoEngine.Source(
                "long.mp4", new File(folder, "long.mp4"), ".mp4", 62300, 0,
                new VideoEngine.Track(0, "h264", "yuv420p"),
                List.of(new VideoEngine.Track(1, "aac", "")));
        VideoEngine.Timeline longIndex = engine.index(longVideo);
        var automatic = VideoEngine.autoSplit(longVideo, longIndex);
        if (automatic.exact() || !automatic.ranges().equals(List.of(
                new VideoEngine.Range(0, 25000), new VideoEngine.Range(25000, 50000), new VideoEngine.Range(50000, 62300)))) {
            throw new AssertionError(automatic);
        }
        var copyRanges = VideoEngine.plan(longVideo, longIndex, automatic.ranges(), false);
        VideoEngine.validatePartLengths(copyRanges);
        File splitFolder = new File(folder, "auto-work");
        if (!splitFolder.mkdir()) throw new IOException("Impossible de créer le dossier de découpe.");
        var copyParts = engine.splitForCopy(longVideo, longIndex, copyRanges, splitFolder);
        for (int i = 0; i < copyRanges.size(); i++) {
            File output = new File(folder, "auto-" + i + ".mp4");
            engine.assembleCopy(longVideo, copyParts, List.of(copyRanges.get(i)), splitFolder, output);
            engine.verifyPartLength(output, i + 1);
        }

        ArrayList<File> mergeInputs = new ArrayList<>();
        for (int i : new int[]{2, 0, 1}) {
            File input = new File(folder, "auto-" + i + ".mp4");
            VideoEngine.Source clip = new VideoEngine.Source(input.getName(), input, ".mp4", 1, 0,
                    longVideo.video(), longVideo.audio());
            File part = new File(folder, "merge-part-" + i + ".mp4");
            engine.mergePart(clip, longVideo, part);
            mergeInputs.add(part);
        }
        engine.joinParts(folder, mergeInputs, longVideo.format(), new File(folder, "merged.mp4"));

        var sparseIndex = new VideoEngine.Timeline(
                List.of(longIndex.keys().get(0), longIndex.keys().get(longIndex.keys().size() - 1)), longIndex.timestamps());
        var precise = VideoEngine.autoSplit(longVideo, sparseIndex);
        if (!precise.exact() || precise.ranges().get(0).end() != 28800
                || precise.ranges().get(precise.ranges().size() - 1).end() != 62300) throw new AssertionError(precise);
        VideoEngine.validatePartLengths(precise.ranges());
        for (int i = 0; i < precise.ranges().size(); i++) {
            File output = new File(folder, "auto-exact-" + i + ".mp4");
            engine.exact(longVideo, List.of(precise.ranges().get(i)), output);
            engine.verifyPartLength(output, i + 1);
        }
        try {
            engine.verifyPartLength(longVideo.file(), 1);
            throw new AssertionError("Un fichier de plus de 29 s devrait être refusé.");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("limite de 29 s")) throw expected;
        }

        File variedInput = new File(folder, "varied.mov");
        VideoEngine.Source varied = new VideoEngine.Source(variedInput.getName(), variedInput, ".mov", 2000, 0,
                new VideoEngine.Track(0, "mpeg4", "yuv420p"), List.of());
        File voiced = new File(folder, "normalized-voiced.mp4");
        File silent = new File(folder, "normalized-silent.mp4");
        VideoEngine.MergeCanvas canvas = new VideoEngine.MergeCanvas(96, 64);
        engine.normalizeMergePart(longVideo, canvas, 1, voiced);
        engine.normalizeMergePart(varied, canvas, 1, silent);
        engine.joinParts(folder, List.of(silent, voiced), "mp4", new File(folder, "normalized-merge.mp4"));
    }
}
