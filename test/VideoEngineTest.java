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
        var choices = ExportCuts.suggest(timeline, List.of(new VideoEngine.Range(251, 1719),
                new VideoEngine.Range(1000, 2000), new VideoEngine.Range(5900, 6000)));
        if (!choices.equals(List.of(
                new ExportCuts.Suggestions(List.of(0L, 1000L), List.of(1000L, 2000L)),
                new ExportCuts.Suggestions(List.of(0L, 2000L), List.of(1000L, 3000L)),
                new ExportCuts.Suggestions(List.of(5000L), List.of(5000L))))) {
            throw new AssertionError(choices);
        }
        List<VideoEngine.Range> requested = List.of(new VideoEngine.Range(4119, 4879), new VideoEngine.Range(251, 719));
        List<VideoEngine.Range> aligned = VideoEngine.plan(source, timeline, requested, false);
        if (!aligned.equals(List.of(new VideoEngine.Range(4000, 5000), new VideoEngine.Range(0, 1000)))) {
            throw new AssertionError(aligned);
        }
        engine.copy(source, timeline, aligned, folder, new File(folder, "copy.mp4"));
        engine.exact(source, VideoEngine.plan(source, timeline, requested, true), new File(folder, "exact.mp4"));
        var oneRequested = List.of(new VideoEngine.Range(251, 719));
        var oneAdjusted = ExportCuts.plan(source, timeline, oneRequested, ExportCuts.Mode.COPY);
        if (!oneAdjusted.equals(List.of(new VideoEngine.Range(0, 1000)))) throw new AssertionError(oneAdjusted);
        try {
            ExportCuts.plan(source, timeline, oneRequested, ExportCuts.Mode.STRICT);
            throw new AssertionError("Une sélection hors images clés ne doit pas être déplacée en mode précis sans réencodage.");
        } catch (ExportCuts.Incompatible expected) {
            if (!expected.getMessage().contains("Segment 1")) throw expected;
        }
        var strict = ExportCuts.plan(source, timeline, aligned, ExportCuts.Mode.STRICT);
        var originalFrames = ExportCuts.reference(engine, source, timeline, strict, null);
        File copied = new File(folder, "copy.mp4");
        var copiedSource = new VideoEngine.Source(copied.getName(), copied, ".mp4", 2000, 0, source.video(), source.audio());
        ExportCuts.verify(engine, copiedSource, originalFrames, null);
        try {
            ExportCuts.verify(engine, copiedSource, List.of(originalFrames.get(1), originalFrames.get(0)), null);
            throw new AssertionError("L’ordre des images doit être vérifié.");
        } catch (ExportCuts.Incompatible expected) {
            if (!expected.getMessage().contains("diffèrent")) throw expected;
        }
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

        var picture = new MergePlanner.Video("h264", "High", 96, 64, "yuv420p", "1:1", 0, "");
        var sound = new MergePlanner.Audio("aac", "LC", 48000, 1, "");
        ArrayList<MergePlanner.Clip> mergeClips = new ArrayList<>();
        for (int i : new int[]{2, 0, 1}) {
            File input = new File(folder, "auto-" + i + ".mp4");
            VideoEngine.Source clip = new VideoEngine.Source(input.getName(), input, ".mp4", 1, 0,
                    longVideo.video(), longVideo.audio());
            mergeClips.add(new MergePlanner.Clip(clip, picture, List.of(sound)));
        }
        var copyPlan = MergePlanner.plan(mergeClips);
        if (copyPlan.conversionCount() != 0) throw new AssertionError(copyPlan);
        ArrayList<File> mergeInputs = new ArrayList<>();
        for (int i = 0; i < mergeClips.size(); i++) {
            File part = new File(folder, "merge-part-" + i + ".mp4");
            engine.prepareMergePart(copyPlan, copyPlan.parts().get(i), part, null);
            mergeInputs.add(part);
        }
        engine.joinParts(folder, mergeInputs, copyPlan.container(), new File(folder, "merged.mp4"));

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
        File soundless = new File(folder, "soundless.mp4");
        VideoEngine.Source noSound = new VideoEngine.Source(soundless.getName(), soundless, ".mp4", 2100, 0,
                longVideo.video(), List.of());
        var portrait = new MergePlanner.Video("mpeg4", "Simple Profile", 64, 96, "yuv420p", "1:1", 0, "");
        var plan = MergePlanner.plan(List.of(new MergePlanner.Clip(varied, portrait, List.of()),
                new MergePlanner.Clip(longVideo, picture, List.of(sound)), new MergePlanner.Clip(noSound, picture, List.of())));
        if (plan.videoConversions() != 1 || plan.audioOnlyConversions() != 1
                || !plan.parts().get(0).reencodeVideo() || plan.parts().get(1).converts()
                || plan.parts().get(2).reencodeVideo() || plan.audio().get(0).channels() != 1)
            throw new AssertionError(plan);

        File voiced = new File(folder, "normalized-voiced.mp4");
        File silent = new File(folder, "normalized-silent.mp4");
        File padded = new File(folder, "normalized-padded.mp4");
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var progress = new java.util.concurrent.atomic.AtomicLong();
        try {
            var conversion = pool.submit(() -> {
                engine.prepareMergePart(plan, plan.parts().get(0), silent, ms -> progress.accumulateAndGet(ms, Math::max));
                return null;
            });
            var copy = pool.submit(() -> {
                engine.prepareMergePart(plan, plan.parts().get(1), voiced, null);
                return null;
            });
            conversion.get();
            copy.get();
        } finally {
            pool.shutdownNow();
        }
        if (progress.get() <= 0) throw new AssertionError("Aucune progression FFmpeg.");
        engine.prepareMergePart(plan, plan.parts().get(2), padded, null);
        engine.joinParts(folder, List.of(silent, voiced, padded), "mp4", new File(folder, "normalized-merge.mp4"));

    }
}
