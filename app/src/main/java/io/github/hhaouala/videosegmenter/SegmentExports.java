package io.github.hhaouala.videosegmenter;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class SegmentExports {
    static final String ROOT = "Download/Video Segmenter/";
    private static final Pattern BATCH = Pattern.compile("(?:^|:)" + Pattern.quote(ROOT)
            + "(Segments-[0-9]{13}-[0-9a-f]{8})(?:/|$)");
    private static final Pattern NUMBER = Pattern.compile("^([0-9]{3,10})-.+");

    static String newBatch() {
        return "Segments-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    static String batchInPath(String path) {
        if (path == null) return "";
        Matcher match = BATCH.matcher(path);
        return match.find() ? match.group(1) : "";
    }

    static long number(String name) {
        Matcher match = NUMBER.matcher(name);
        return match.matches() ? Long.parseLong(match.group(1)) : Long.MAX_VALUE;
    }

    private SegmentExports() {}
}
