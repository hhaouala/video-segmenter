package io.github.hhaouala.videosegmenter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

public final class CompressionTest {
    public static void main(String[] args) throws Exception {
        File folder = new File(args[0]);
        VideoEngine engine = new VideoEngine(folder.getPath());
        for (String extension : List.of(".avi", ".mp4", ".webm")) {
            File file = new File(folder, "large" + extension);
            VideoEngine.Source source = engine.probe(file, file.getName());
            File workspace = Files.createTempDirectory(folder.toPath(), "compression").toFile();
            var estimates = engine.estimateCompression(source, workspace);
            if (estimates.size() != VideoEngine.CompressionProfile.values().length) throw new AssertionError(estimates);
            for (int i = 0; i < estimates.size(); i++) {
                var estimate = estimates.get(i);
                if (estimate.profile().ordinal() != i || estimate.bytes() <= 0
                        || estimate.bytes() > file.length() || estimate.milliseconds() <= 0) {
                    throw new AssertionError(estimate);
                }
                VideoEngine.Compression result = engine.compressLosslessly(source, workspace, estimate.profile(), percent -> {});
                if (!result.savedSpace()) throw new AssertionError(extension + " " + estimate.profile() + " : aucun gain vérifié.");
                System.out.printf("%s %s : %d → %d octets, estimation %d octets et %d ms%n",
                        extension, estimate.profile(), result.originalBytes(), result.resultBytes(),
                        estimate.bytes(), estimate.milliseconds());
            }
        }
        for (String extension : List.of(".avi", ".mp4", ".webm")) {
            File input = new File(folder, "large" + extension);
            var original = engine.probe(input, input.getName());
            File workspace = Files.createTempDirectory(folder.toPath(), "quality").toFile();
            var estimates = engine.estimateQuality(original, workspace, percent -> {});
            if (estimates.size() != 3) throw new AssertionError(estimates);
            long previous = input.length();
            for (var estimate : estimates) {
                if (!estimate.lossy() || estimate.bytes() <= 0 || estimate.milliseconds() <= 0) {
                    throw new AssertionError(estimate);
                }
                var result = engine.compressQuality(original, workspace, estimate.profile(), percent -> {});
                if (result.resultBytes() >= previous) throw new AssertionError(extension + " " + estimate + " " + result);
                var output = engine.probe(result.file(), result.file().getName());
                if (output.audio().size() != original.audio().size() || !output.extension().equals(extension)) {
                    throw new AssertionError(output);
                }
                System.out.printf("%s %s avec perte : %d octets (estimé %d), %s / %s%n",
                        extension, estimate.profile().label(true), result.resultBytes(), estimate.bytes(),
                        output.video().codec(), output.audio().get(0).codec());
                previous = result.resultBytes();
                Files.move(result.file().toPath(), new File(folder, estimate.profile().name() + extension).toPath());
            }
        }
        String batch = SegmentExports.newBatch();
        if (!batch.equals(SegmentExports.batchInPath("primary:" + SegmentExports.ROOT + batch + "/001-video.mp4"))
                || !batch.equals(SegmentExports.batchInPath(SegmentExports.ROOT + batch + "/"))
                || !SegmentExports.batchInPath("Download/Autre/" + batch + "/").isEmpty()
                || SegmentExports.number("001-video.mp4") >= SegmentExports.number("010-video.mp4")) {
            throw new AssertionError("Identification du lot et ordre des segments invalides.");
        }
        File avi = new File(folder, "large.avi");
        var source = engine.probe(avi, avi.getName());
        var index = engine.index(source);
        var ranges = VideoEngine.plan(source, index, List.of(new VideoEngine.Range(0, 1000),
                new VideoEngine.Range(2000, 3000)), false);
        File workspace = Files.createTempDirectory(folder.toPath(), "avi").toFile();
        var parts = engine.splitForCopy(source, index, ranges, workspace);
        File first = new File(workspace, "first.avi");
        File last = new File(workspace, "last.avi");
        engine.assembleCopy(source, parts, List.of(ranges.get(0)), workspace, first);
        engine.assembleCopy(source, parts, List.of(ranges.get(1)), workspace, last);
        var plan = MergePlanner.plan(List.of(engine.probeMerge(first, first.getName()), engine.probeMerge(last, last.getName())));
        if (!"avi".equals(plan.container()) || plan.conversionCount() != 0) throw new AssertionError(plan);
        File joined = new File(workspace, "joined.avi");
        engine.joinParts(workspace, List.of(first, last), "avi", joined);
        var merged = engine.verifyExport(source, joined);
        if (Math.abs(merged.duration() - 2000) > 100) throw new AssertionError(merged);
        System.out.println("Segmentation et fusion AVI vérifiées.");

        var mergeEstimates = engine.estimateCompression(merged, workspace);
        if (mergeEstimates.size() != VideoEngine.CompressionProfile.values().length) {
            throw new AssertionError(mergeEstimates);
        }
        for (var estimate : mergeEstimates) {
            var profileWorkspace = Files.createTempDirectory(workspace.toPath(), "merged-profile").toFile();
            var compressed = engine.compressLosslessly(merged, profileWorkspace, estimate.profile(), percent -> {});
            if (!compressed.savedSpace() || !compressed.file().getName().endsWith(".avi")
                    || estimate.bytes() <= 0 || estimate.milliseconds() <= 0) {
                throw new AssertionError(estimate + " " + compressed);
            }
            var verified = engine.probe(compressed.file(), compressed.file().getName());
            if (Math.abs(verified.duration() - merged.duration()) > 100 || verified.audio().size() != merged.audio().size()) {
                throw new AssertionError(verified);
            }
        }
        System.out.println("Les quatre profils et leurs estimations ont été vérifiés sur un fichier fusionné.");

        try {
            engine.probe(new File(folder, "corrupt.mp4"), "corrupt.mp4");
            throw new AssertionError("Corruption ignorée.");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("corrompu")) throw expected;
        }
        try {
            engine.probe(new File(folder, "unsupported.mp4"), "unsupported.mp4");
            throw new AssertionError("Codec incompatible accepté.");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("Codec vidéo non pris en charge")) throw expected;
        }
    }
}
