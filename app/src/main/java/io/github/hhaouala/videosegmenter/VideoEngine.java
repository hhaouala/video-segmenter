package io.github.hhaouala.videosegmenter;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONObject;

final class VideoEngine {
    static final Map<String, String> CONTAINERS = Map.of(
            ".mp4", "mp4", ".m4v", "mp4", ".mov", "mov", ".mkv", "matroska", ".webm", "webm");
    static final Map<String, String> VIDEO_ENCODERS = Map.of("h264", "libx264", "ffv1", "ffv1");
    static final Map<String, String> AUDIO_ENCODERS = Map.of(
            "aac", "aac", "flac", "flac", "alac", "alac",
            "pcm_s16le", "pcm_s16le", "pcm_s24le", "pcm_s24le", "pcm_s32le", "pcm_s32le",
            "pcm_f32le", "pcm_f32le", "pcm_s16be", "pcm_s16be", "pcm_s24be", "pcm_s24be");
    private static final List<String> INPUT = List.of("-protocol_whitelist", "file", "-format_whitelist", "mov,matroska,webm");

    static final long MAX_PART_MS = 29_000;
    private static final long AUTO_TARGET_MS = 28_800;
    record Range(long start, long end) {}
    record AutoSplit(List<Range> ranges, boolean exact) {}
    record CopyParts(List<Long> starts, List<File> files) {}
    record Track(int index, String codec, String pixelFormat) {}
    record Mark(long ms, long us) {}
    record Timeline(List<Mark> keys, List<Long> timestamps) {}
    record Source(String name, File file, String extension, long duration,
                  long offsetUs, Track video, List<Track> audio) {
        String format() { return CONTAINERS.get(extension.toLowerCase(Locale.ROOT)); }

        boolean canBeExact() {
            if (!VIDEO_ENCODERS.containsKey(video.codec)) return false;
            for (Track track : audio) if (!AUDIO_ENCODERS.containsKey(track.codec)) return false;
            return true;
        }

        boolean hasAac() {
            for (Track track : audio) if ("aac".equals(track.codec)) return true;
            return false;
        }
    }

    private final String binaries;
    private Process active;
    private boolean cancelled;

    VideoEngine(String binaries) {
        this.binaries = binaries;
    }

    synchronized void resetCancellation() { cancelled = false; }

    synchronized void cancel() {
        cancelled = true;
        if (active != null) active.destroyForcibly();
    }

    synchronized void checkCancelled() throws IOException {
        if (cancelled) throw new IOException("Traitement annulé.");
    }

    private interface LineConsumer { void accept(String line); }

    private void run(String program, List<String> options, LineConsumer consume) throws Exception {
        ArrayList<String> command = new ArrayList<>();
        command.add(new File(binaries, "libsegmenter" + program + ".so").getAbsolutePath());
        command.addAll(options);
        Process process;
        synchronized (this) {
            checkCancelled();
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            active = process;
        }
        try {
            StringBuilder tail = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (consume != null) consume.accept(line);
                    if (tail.length() > 3500) tail.delete(0, tail.length() - 2300);
                    tail.append(line).append('\n');
                }
            }
            int result = process.waitFor();
            checkCancelled();
            if (result != 0) throw new IOException(tail.isEmpty() ? "Le moteur vidéo a interrompu le traitement." : tail.toString().trim());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            synchronized (this) { active = null; }
        }
    }

    static String extension(String name) throws IOException {
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String extension = name.substring(dot);
            if (CONTAINERS.containsKey(extension.toLowerCase(Locale.ROOT))) return extension;
        }
        throw new IOException("Choisissez un fichier MP4, M4V, MOV, MKV ou WebM.");
    }

    private JSONObject metadata(File file) throws Exception {
        ArrayList<String> flags = new ArrayList<>(List.of("-v", "error"));
        flags.addAll(INPUT);
        flags.addAll(List.of("-show_format", "-show_streams", "-show_data_hash", "sha256", "-of", "json", file.getAbsolutePath()));
        StringBuilder json = new StringBuilder();
        run("ffprobe", flags, line -> json.append(line).append('\n'));
        return new JSONObject(json.toString());
    }

    Source probe(File file, String name) throws Exception {
        JSONObject data = metadata(file);
        JSONObject format = data.getJSONObject("format");
        double duration = format.optDouble("duration");
        if (!Double.isFinite(duration) || duration <= 0) throw new IOException("La durée de cette vidéo est introuvable.");
        double offset = format.optDouble("start_time", 0);
        Track video = null;
        ArrayList<Track> audio = new ArrayList<>();
        JSONArray streams = data.getJSONArray("streams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject stream = streams.getJSONObject(i);
            String kind = stream.getString("codec_type");
            Track track = new Track(stream.getInt("index"), stream.optString("codec_name"), stream.optString("pix_fmt"));
            JSONObject disposition = stream.optJSONObject("disposition");
            if ("audio".equals(kind)) audio.add(track);
            if ("video".equals(kind) && (disposition == null || disposition.optInt("attached_pic") == 0)) {
                if (video != null) throw new IOException("Le fichier doit contenir une seule piste vidéo principale.");
                video = track;
            }
        }
        if (video == null) throw new IOException("Aucune piste vidéo détectée.");
        return new Source(name, file, extension(name), Math.round(duration * 1000), Math.round(offset * 1000000), video, audio);
    }

    Timeline index(Source source) throws Exception {
        ArrayList<String> flags = new ArrayList<>(List.of("-v", "error"));
        flags.addAll(INPUT);
        flags.addAll(List.of("-select_streams", Integer.toString(source.video.index), "-show_packets",
                "-show_entries", "packet=pts_time,flags", "-of", "compact=p=0:nk=1", source.file.getAbsolutePath()));
        TreeMap<Long, Mark> marks = new TreeMap<>();
        ArrayList<Long> all = new ArrayList<>();
        run("ffprobe", flags, line -> {
            String[] fields = line.split("\\|");
            if (fields.length < 2) return;
            try {
                double timestamp = Double.parseDouble(fields[0]);
                if (!Double.isFinite(timestamp)) return;
                long pts = Math.round(timestamp * 1000000) - source.offsetUs;
                long ms = Math.round(pts / 1000.0);
                all.add(pts);
                if (fields[1].contains("K") && ms >= 0 && ms < source.duration) {
                    marks.put(ms, new Mark(ms, Math.max(0, pts)));
                }
            } catch (NumberFormatException ignored) {}
        });
        if (!marks.isEmpty()) marks.put(source.duration, new Mark(source.duration, -1));
        Collections.sort(all);
        return new Timeline(new ArrayList<>(marks.values()), all);
    }

    static List<Range> plan(Source source, Timeline timeline, List<Range> requested, boolean exact) throws IOException {
        if (requested.isEmpty()) throw new IOException("Ajoutez au moins un segment.");
        ArrayList<Range> result = new ArrayList<>();
        for (int i = 0; i < requested.size(); i++) {
            Range range = requested.get(i);
            if (range.start < 0 || range.end <= range.start || range.end > source.duration) {
                throw new IOException("Les bornes du segment " + (i + 1) + " sont hors de la vidéo.");
            }
            if (exact) {
                if (!source.canBeExact()) throw new IOException("La coupe précise est indisponible pour ces codecs.");
                int position = Collections.binarySearch(timeline.timestamps, range.start * 1000);
                if (position < 0) position = -position - 1;
                if (position >= timeline.timestamps.size() || timeline.timestamps.get(position) >= range.end * 1000) {
                    throw new IOException("Le segment " + (i + 1) + " ne contient aucune image horodatée. Élargissez ses bornes.");
                }
                result.add(range);
                continue;
            }

            List<Mark> keys = timeline.keys;
            if (keys.size() < 2) throw new IOException("Aucune image clé exploitable dans ce fichier.");
            long start = keys.get(0).ms;
            long end = source.duration;
            for (Mark key : keys) {
                if (key.ms <= range.start) start = key.ms;
                if (key.ms >= range.end) { end = key.ms; break; }
            }
            if (end <= start) throw new IOException("Le segment " + (i + 1) + " ne contient aucune image clé exploitable.");
            result.add(new Range(start, end));
        }
        return result;
    }

    static AutoSplit autoSplit(Source source, Timeline timeline) throws IOException {
        List<Range> copy = splitAtKeys(source.duration, timeline.keys);
        if (!copy.isEmpty()) return new AutoSplit(copy, false);

        if (!source.canBeExact()) {
            throw new IOException("Les images clés sont trop espacées pour découper cette vidéo en fichiers de 29 s maximum. Le mode précis est indisponible pour ses codecs.");
        }
        ArrayList<Range> ranges = new ArrayList<>();
        long start = 0;
        while (start < source.duration) {
            long end = Math.min(start + AUTO_TARGET_MS, source.duration);
            int next = Collections.binarySearch(timeline.timestamps, end * 1000);
            if (next < 0) next = -next - 1;
            // Keep a final audio tail with the last image when it fits.
            if (next == timeline.timestamps.size() && source.duration - start <= MAX_PART_MS) end = source.duration;
            ranges.add(new Range(start, end));
            start = end;
        }
        return new AutoSplit(plan(source, timeline, ranges, true), true);
    }

    private static List<Range> splitAtKeys(long duration, List<Mark> keys) {
        if (keys.size() < 2) return List.of();
        ArrayList<Range> ranges = new ArrayList<>();
        long start = 0;
        int next = 1;
        while (start < duration) {
            long end = start;
            while (next < keys.size() && keys.get(next).ms - start <= AUTO_TARGET_MS) end = keys.get(next++).ms;
            if (end == start && next < keys.size() && keys.get(next).ms - start <= MAX_PART_MS) end = keys.get(next++).ms;
            if (end == start) return List.of();
            ranges.add(new Range(start, end));
            start = end;
        }
        return ranges;
    }

    static void validatePartLengths(List<Range> ranges) throws IOException {
        for (int i = 0; i < ranges.size(); i++) {
            Range range = ranges.get(i);
            if (range.end - range.start > MAX_PART_MS) {
                throw new IOException("Le segment " + (i + 1) + " dépasse 29 s après calcul des bornes. Raccourcissez-le ou choisissez la coupe précise si elle est disponible.");
            }
        }
    }

    private static String seconds(long micros) {
        return String.format(Locale.ROOT, "%d.%06d", micros / 1000000, micros % 1000000);
    }

    private long durationMicros(File part) throws Exception {
        ArrayList<String> flags = new ArrayList<>(List.of("-v", "error"));
        flags.addAll(INPUT);
        flags.addAll(List.of("-show_entries", "format=duration", "-of", "default=nw=1:nk=1", part.getAbsolutePath()));
        StringBuilder value = new StringBuilder();
        run("ffprobe", flags, value::append);
        try {
            return Math.round(Double.parseDouble(value.toString()) * 1000000);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private ArrayList<String> ffmpeg() {
        return new ArrayList<>(List.of("-hide_banner", "-nostdin", "-v", "error", "-xerror", "-y"));
    }

    private static void addInput(List<String> cmd, File file) {
        cmd.addAll(INPUT);
        cmd.addAll(List.of("-i", file.getAbsolutePath()));
    }

    private static void mapSource(List<String> cmd, Source source) {
        cmd.addAll(List.of("-map", "0:" + source.video.index));
        for (Track track : source.audio) cmd.addAll(List.of("-map", "0:" + track.index));
        cmd.addAll(List.of("-map_chapters", "-1", "-c", "copy"));
    }

    void preview(Source source, File output) throws Exception {
        ArrayList<String> cmd = ffmpeg();
        addInput(cmd, source.file);
        cmd.addAll(List.of("-map", "0:" + source.video.index, "-map", "0:a:0?", "-vf",
                "scale=w='min(iw,960)':h=-2:force_divisible_by=2", "-pix_fmt", "yuv420p",
                "-c:v", "libx264", "-threads:v", "3", "-preset", "ultrafast", "-crf", "24",
                "-c:a", "aac", "-b:a", "112k", "-movflags", "+faststart", output.getAbsolutePath()));
        run("ffmpeg", cmd, null);
    }

    void copy(Source source, Timeline timeline, List<Range> ranges, File folder, File output) throws Exception {
        CopyParts parts = splitForCopy(source, timeline, ranges, folder);
        assembleCopy(source, parts, ranges, folder, output);
    }

    CopyParts splitForCopy(Source source, Timeline timeline, List<Range> ranges, File folder) throws Exception {
        java.util.HashSet<Long> requested = new java.util.HashSet<>();
        for (Range range : ranges) {
            requested.add(range.start);
            requested.add(range.end);
        }
        Mark first = timeline.keys.get(0);
        ArrayList<Long> starts = new ArrayList<>();
        starts.add(first.ms);
        ArrayList<String> times = new ArrayList<>();
        for (Mark mark : timeline.keys) {
            if (mark.ms > first.ms && mark.ms < source.duration && requested.contains(mark.ms)) {
                starts.add(mark.ms);
                times.add(seconds(mark.us - first.us));
            }
        }
        String ext = source.extension.toLowerCase(Locale.ROOT);
        ArrayList<String> command = ffmpeg();
        addInput(command, source.file);
        mapSource(command, source);
        if (times.isEmpty()) {
            command.addAll(List.of("-f", source.format(), new File(folder, "part-0" + ext).getAbsolutePath()));
        } else {
            command.addAll(List.of("-f", "segment", "-segment_format", source.format(),
                    "-segment_times", String.join(",", times), "-segment_time_delta", "0.000002", "-reset_timestamps", "1",
                    new File(folder, "part-%d" + ext).getAbsolutePath()));
        }
        run("ffmpeg", command, null);

        ArrayList<File> files = new ArrayList<>();
        for (int i = 0; i < starts.size(); i++) {
            File file = new File(folder, "part-" + i + ext);
            if (!file.isFile()) throw new IOException("Le conteneur ne permet pas une coupe sans réencodage à ces bornes.");
            files.add(file);
        }
        if (new File(folder, "part-" + starts.size() + ext).isFile()) {
            throw new IOException("Le conteneur a produit des bornes de coupe inattendues.");
        }
        return new CopyParts(starts, files);
    }

    void assembleCopy(Source source, CopyParts parts, List<Range> ranges, File folder, File output) throws Exception {
        if (ranges.size() == 1) {
            Range range = ranges.get(0);
            int start = Collections.binarySearch(parts.starts, range.start);
            if (start >= 0) {
                long end = start + 1 < parts.starts.size() ? parts.starts.get(start + 1) : source.duration;
                if (end == range.end) {
                    Files.copy(parts.files.get(start).toPath(), output.toPath());
                    return;
                }
            }
        }
        String ext = source.extension.toLowerCase(Locale.ROOT);
        StringBuilder list = new StringBuilder("ffconcat version 1.0\n");
        Map<Integer, Long> partDurations = new TreeMap<>();
        for (Range range : ranges) {
            int index = Collections.binarySearch(parts.starts, range.start);
            if (index < 0) throw new IOException("Une borne n’est plus disponible.");
            while (index < parts.starts.size() && parts.starts.get(index) < range.end) {
                File partFile = parts.files.get(index);
                String part = partFile.getName();
                long next = index + 1 < parts.starts.size() ? parts.starts.get(index + 1) : source.duration;
                long durationUs = (next - parts.starts.get(index)) * 1000;
                // A WebM part may contain one audio packet past the nominal video boundary.
                if (".webm".equals(ext)) {
                    if (!partDurations.containsKey(index)) partDurations.put(index, durationMicros(partFile));
                    durationUs = Math.max(durationUs, partDurations.get(index));
                }
                list.append("file '").append(part).append("'\nduration ")
                        .append(seconds(durationUs)).append('\n');
                index++;
            }
        }
        File selection = new File(folder, "selection.ffconcat");
        Files.write(selection.toPath(), list.toString().getBytes(StandardCharsets.UTF_8));
        ArrayList<String> concat = ffmpeg();
        // Adjacent audio packets can round to the same or a slightly earlier tick.
        // Let FFmpeg fix mux timestamps while copying the original packet payloads.
        concat.remove("-xerror");
        concat.addAll(List.of("-f", "concat", "-safe", "1", "-protocol_whitelist", "file",
                "-i", selection.getAbsolutePath(), "-map", "0", "-c", "copy", "-f", source.format(), output.getAbsolutePath()));
        run("ffmpeg", concat, null);
    }

    void exact(Source source, List<Range> ranges, File output) throws Exception {
        ArrayList<String> cmd = ffmpeg();
        cmd.addAll(List.of("-filter_complex_threads", "2"));
        ArrayList<String> filters = new ArrayList<>();
        StringBuilder concatInputs = new StringBuilder();
        for (int i = 0; i < ranges.size(); i++) {
            Range range = ranges.get(i);
            String length = seconds((range.end - range.start) * 1000);
            cmd.addAll(List.of("-threads", "1", "-ss", seconds(range.start * 1000), "-t", length));
            addInput(cmd, source.file);
            String video = "[v" + i + "]";
            filters.add("[" + i + ":" + source.video.index + "]trim=end=" + length + ",setpts=PTS-STARTPTS" + video);
            concatInputs.append(video);
            for (int j = 0; j < source.audio.size(); j++) {
                String audio = "[a" + i + "_" + j + "]";
                filters.add("[" + i + ":" + source.audio.get(j).index + "]aresample=async=1:first_pts=0,apad,atrim=duration="
                        + length + ",asetpts=PTS-STARTPTS" + audio);
                concatInputs.append(audio);
            }
        }
        StringBuilder labels = new StringBuilder("[video]");
        for (int j = 0; j < source.audio.size(); j++) labels.append("[audio").append(j).append("]");
        filters.add(concatInputs + "concat=n=" + ranges.size() + ":v=1:a=" + source.audio.size() + labels);
        cmd.addAll(List.of("-filter_complex", String.join(";", filters), "-map", "[video]", "-map_chapters", "-1",
                "-c:v", VIDEO_ENCODERS.get(source.video.codec), "-threads:v", "3", "-fps_mode", "passthrough",
                "-enc_time_base:v", "1:1000000", "-pix_fmt", "+" + source.video.pixelFormat));
        if ("h264".equals(source.video.codec)) cmd.addAll(List.of("-qp", "0", "-preset", "fast"));
        for (int j = 0; j < source.audio.size(); j++) {
            String codec = source.audio.get(j).codec;
            cmd.addAll(List.of("-map", "[audio" + j + "]", "-c:a:" + j, AUDIO_ENCODERS.get(codec)));
            if ("aac".equals(codec)) cmd.addAll(List.of("-q:a:" + j, "2"));
        }
        cmd.addAll(List.of("-f", source.format(), output.getAbsolutePath()));
        run("ffmpeg", cmd, null);
    }

    void mergePart(Source clip, Source outputFormat, File output) throws Exception {
        ArrayList<String> cmd = ffmpeg();
        addInput(cmd, clip.file);
        mapSource(cmd, clip);
        if ("mp4".equals(outputFormat.format()) || "mov".equals(outputFormat.format())) {
            cmd.addAll(List.of("-video_track_timescale", "90000"));
        }
        cmd.addAll(List.of("-f", outputFormat.format(), output.getAbsolutePath()));
        run("ffmpeg", cmd, null);
    }

    record MergeCanvas(int width, int height) {}

    MergeCanvas mergeCanvas(Source first) throws Exception {
        JSONObject stream = metadata(first.file).getJSONArray("streams").getJSONObject(first.video.index);
        double width = stream.getInt("width");
        double height = stream.getInt("height");
        String[] aspect = stream.optString("sample_aspect_ratio").split(":");
        if (aspect.length == 2) {
            double ratio = Double.parseDouble(aspect[0]) / Double.parseDouble(aspect[1]);
            if (Double.isFinite(ratio) && ratio > 0) width *= ratio;
        }
        JSONArray sideData = stream.optJSONArray("side_data_list");
        if (sideData != null) {
            for (int i = 0; i < sideData.length(); i++) {
                int rotation = sideData.getJSONObject(i).optInt("rotation", 0);
                if (Math.abs(rotation) % 180 == 90) {
                    double originalWidth = width;
                    width = height;
                    height = originalWidth;
                    break;
                }
            }
        }
        double scale = Math.min(1, 1920 / Math.max(width, height));
        return new MergeCanvas(Math.max(2, (int) (width * scale / 2) * 2),
                Math.max(2, (int) (height * scale / 2) * 2));
    }

    void normalizeMergePart(Source clip, MergeCanvas canvas, int audioTracks, File output) throws Exception {
        ArrayList<String> cmd = ffmpeg();
        cmd.addAll(List.of("-filter_complex_threads", "2", "-threads", "2"));
        addInput(cmd, clip.file);
        int width = canvas.width;
        int height = canvas.height;
        String length = seconds(clip.duration * 1000);
        String fit = "scale=w='max(2,min(" + width + ",trunc(" + height + "*dar/2)*2))'"
                + ":h='max(2,min(" + height + ",trunc(" + width + "/dar/2)*2))'";
        ArrayList<String> filters = new ArrayList<>();
        filters.add("[0:" + clip.video.index + "]" + fit + ",setsar=1,format=yuv420p,pad="
                + width + ":" + height + ":(ow-iw)/2:(oh-ih)/2,fps=30[v]");
        for (int i = 0; i < audioTracks; i++) {
            String audio = i < clip.audio.size()
                    ? "[0:" + clip.audio.get(i).index + "]aresample=48000:async=1:first_pts=0,aformat=channel_layouts=stereo,apad"
                    : "anullsrc=r=48000:cl=stereo";
            filters.add(audio + ",atrim=duration=" + length + "[a" + i + "]");
        }
        cmd.addAll(List.of("-filter_complex", String.join(";", filters), "-map", "[v]", "-map_metadata", "-1", "-map_chapters", "-1",
                "-c:v", "libx264", "-threads:v", "3", "-preset", "veryfast", "-crf", "18",
                "-profile:v", "high", "-g", "60", "-video_track_timescale", "90000"));
        for (int i = 0; i < audioTracks; i++) cmd.addAll(List.of("-map", "[a" + i + "]"));
        if (audioTracks > 0) cmd.addAll(List.of("-c:a", "aac", "-b:a", "192k", "-shortest"));
        cmd.addAll(List.of("-t", length, "-f", "mp4", output.getAbsolutePath()));
        run("ffmpeg", cmd, null);
    }

    List<String> mergeSignature(File file) throws Exception {
        JSONArray streams = metadata(file).getJSONArray("streams");
        ArrayList<String> signature = new ArrayList<>();
        for (int i = 0; i < streams.length(); i++) {
            JSONObject track = streams.getJSONObject(i);
            JSONArray fields = new JSONArray();
            for (String field : List.of("codec_type", "codec_name", "format", "profile", "extradata_hash",
                    "width", "height", "pix_fmt", "sample_aspect_ratio", "field_order", "color_range",
                    "color_space", "color_transfer", "color_primaries", "sample_rate", "channels",
                    "channel_layout", "time_base", "side_data_list")) {
                fields.put(track.optString(field, ""));
            }
            signature.add(fields.toString());
        }
        return signature;
    }

    void joinParts(File folder, List<File> clips, String format, File output) throws Exception {
        StringBuilder contents = new StringBuilder("ffconcat version 1.0\n");
        for (File clip : clips) contents.append("file '").append(clip.getName()).append("'\n");
        File list = new File(folder, "merge.ffconcat");
        Files.write(list.toPath(), contents.toString().getBytes(StandardCharsets.UTF_8));
        ArrayList<String> command = ffmpeg();
        command.remove("-xerror");
        command.addAll(List.of("-f", "concat", "-safe", "1", "-protocol_whitelist", "file",
                "-i", list.getAbsolutePath(), "-map", "0", "-map_chapters", "-1", "-c", "copy",
                "-f", format, output.getAbsolutePath()));
        run("ffmpeg", command, null);
    }

    void verifyPartLength(File output, int number) throws Exception {
        long micros = durationMicros(output);
        if (micros <= 0 || micros > MAX_PART_MS * 1000) {
            throw new IOException("La durée du fichier " + number + " ne respecte pas la limite de 29 s. Raccourcissez le segment ou essayez le mode précis.");
        }
    }

    Source verifyExport(Source source, File output) throws Exception {
        Source rendered = probe(output, output.getName());
        if (!rendered.video.codec.equals(source.video.codec) || rendered.audio.size() != source.audio.size()) {
            throw new IOException("L’export ne conserve pas les pistes et codecs de la source.");
        }
        for (int i = 0; i < source.audio.size(); i++) {
            if (!source.audio.get(i).codec.equals(rendered.audio.get(i).codec)) {
                throw new IOException("L’export ne conserve pas le codec d’une piste audio.");
            }
        }
        return rendered;
    }
}
