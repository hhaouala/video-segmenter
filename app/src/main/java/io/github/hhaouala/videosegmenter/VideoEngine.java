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
            ".mp4", "mp4", ".m4v", "mp4", ".mov", "mov", ".mkv", "matroska", ".webm", "webm", ".avi", "avi");
    static final Map<String, String> VIDEO_ENCODERS = Map.of("h264", "libx264", "ffv1", "ffv1", "vp9", "libvpx-vp9");
    static final Map<String, String> AUDIO_ENCODERS = Map.of(
            "aac", "aac", "flac", "flac", "alac", "alac",
            "pcm_s16le", "pcm_s16le", "pcm_s24le", "pcm_s24le", "pcm_s32le", "pcm_s32le",
            "pcm_f32le", "pcm_f32le", "pcm_s16be", "pcm_s16be", "pcm_s24be", "pcm_s24be");
    private static final List<String> INPUT = List.of("-protocol_whitelist", "file", "-format_whitelist", "mov,matroska,webm,avi");

    private static final java.util.Set<String> VIDEO_DECODERS = java.util.Set.of(
            "h264", "hevc", "vp8", "vp9", "ffv1", "prores", "mpeg4", "mpeg2video", "mjpeg",
            "h263", "h263p", "msmpeg4v2", "msmpeg4v3", "dvvideo", "rawvideo", "huffyuv", "utvideo", "wmv1", "wmv2", "wmv3");
    private static final java.util.Set<String> AUDIO_DECODERS = java.util.Set.of(
            "aac", "mp3", "opus", "vorbis", "flac", "alac", "ac3", "eac3", "dts",
            "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le", "pcm_f64le", "pcm_s16be", "pcm_s24be",
            "pcm_u8", "pcm_s8", "adpcm_ima_wav", "adpcm_ms");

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
    private final java.util.Map<Process, Long> active = new java.util.HashMap<>();
    private boolean cancelled;
    private boolean paused;
    private final java.util.function.BiConsumer<Long, Boolean> processPause;

    VideoEngine(String binaries) {
        this(binaries, null);
    }

    VideoEngine(String binaries, java.util.function.BiConsumer<Long, Boolean> processPause) {
        this.binaries = binaries;
        this.processPause = processPause;
    }

    synchronized void setPaused(boolean value) {
        paused = value;
        if (processPause != null) {
            active.forEach((process, pid) -> {
                if (process.isAlive()) processPause.accept(pid, value);
            });
        }
        notifyAll();
    }

    synchronized void resetCancellation() { cancelled = false; }

    synchronized void cancel() {
        cancelled = true;
        for (Process process : active.keySet()) process.destroyForcibly();
        notifyAll();
    }

    synchronized void checkCancelled() throws IOException {
        if (cancelled) throw new IOException("Traitement annulé.");
    }

    synchronized void awaitRunning() throws IOException, InterruptedException {
        while (paused && !cancelled) wait();
        checkCancelled();
    }

    private interface LineConsumer { void accept(String line); }

    private void run(String program, List<String> options, LineConsumer consume) throws Exception {
        ArrayList<String> command = new ArrayList<>();
        // Android does not expose Process.pid(). The shell reports its PID before
        // replacing itself with FFmpeg; the executable and its arguments stay positional.
        if (processPause != null) command.addAll(List.of("sh", "-c",
                "printf 'segmenter-pid:%s\\n' \"$$\"; exec \"$@\"", "segmenter"));
        command.add(new File(binaries, "libsegmenter" + program + ".so").getAbsolutePath());
        command.addAll(options);
        Process process;
        BufferedReader output;
        synchronized (this) {
            awaitRunning();
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            output = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            try {
                long pid = 0;
                if (processPause != null) {
                    String header = output.readLine();
                    if (header == null || !header.startsWith("segmenter-pid:")) {
                        throw new IOException("Impossible d’identifier le processus vidéo.");
                    }
                    pid = Long.parseLong(header.substring("segmenter-pid:".length()));
                }
                active.put(process, pid);
            } catch (IOException | RuntimeException error) {
                process.destroyForcibly();
                output.close();
                throw error;
            }
        }
        try {
            StringBuilder tail = new StringBuilder();
            try (BufferedReader reader = output) {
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
            synchronized (this) { active.remove(process); }
        }
    }

    static String extension(String name) throws IOException {
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String extension = name.substring(dot);
            if (CONTAINERS.containsKey(extension.toLowerCase(Locale.ROOT))) return extension;
        }
        throw new IOException("Format non pris en charge. Formats acceptés : MP4, AVI, WebM, M4V, MOV et MKV.");
    }

    private JSONObject metadata(File file) throws Exception {
        ArrayList<String> flags = new ArrayList<>(List.of("-v", "error"));
        flags.addAll(INPUT);
        flags.addAll(List.of("-show_format", "-show_streams", "-show_data_hash", "sha256", "-of", "json", file.getAbsolutePath()));
        StringBuilder json = new StringBuilder();
        try {
            run("ffprobe", flags, line -> json.append(line).append('\n'));
            return new JSONObject(json.toString());
        } catch (IOException error) {
            checkCancelled();
            String message = error.getMessage();
            if (message != null && message.contains("not on whitelist")) {
                throw new IOException("Le format réel du fichier est incompatible. Formats acceptés : MP4, AVI, WebM, M4V, MOV et MKV.", error);
            }
            throw new IOException("Fichier vidéo corrompu, incomplet ou illisible.", error);
        } catch (org.json.JSONException error) {
            throw new IOException("Les métadonnées de la vidéo sont corrompues ou illisibles.", error);
        }
    }

    Source probe(File file, String name) throws Exception {
        return source(metadata(file), file, name);
    }

    private Source source(JSONObject data, File file, String name) throws Exception {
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
        if (video == null) throw new IOException("Aucune piste vidéo lisible. Le fichier est incomplet ou corrompu.");
        if (!VIDEO_DECODERS.contains(video.codec)) throw new IOException("Codec vidéo non pris en charge : " + codecName(video));
        for (Track track : audio) {
            if (!AUDIO_DECODERS.contains(track.codec)) throw new IOException("Codec audio non pris en charge : " + codecName(track));
        }
        return new Source(name, file, extension(name), Math.round(duration * 1000), Math.round(offset * 1000000), video, audio);
    }

    private static String codecName(Track track) {
        return track.codec.isBlank() ? "codec indéterminé" : track.codec.toUpperCase(Locale.ROOT);
    }

    Timeline index(Source source) throws Exception {
        return index(source, null);
    }

    Timeline index(Source source, java.util.function.LongConsumer progress) throws Exception {
        ArrayList<String> flags = new ArrayList<>(List.of("-v", "error"));
        flags.addAll(INPUT);
        if ("avi".equals(source.format())) flags.addAll(List.of("-fflags", "+genpts"));
        flags.addAll(List.of("-select_streams", Integer.toString(source.video.index), "-show_packets",
                "-show_entries", "packet=pts_time,dts_time,flags", "-of", "compact=p=0:nk=1", source.file.getAbsolutePath()));
        TreeMap<Long, Mark> marks = new TreeMap<>();
        ArrayList<Long> all = new ArrayList<>();
        run("ffprobe", flags, line -> {
            String[] fields = line.split("\\|");
            if (fields.length < 3) return;
            try {
                double timestamp = Double.parseDouble("N/A".equals(fields[0]) ? fields[1] : fields[0]);
                if (!Double.isFinite(timestamp)) return;
                long pts = Math.round(timestamp * 1000000) - source.offsetUs;
                long ms = Math.round(pts / 1000.0);
                all.add(pts);
                if (progress != null) progress.accept(ms);
                if (fields[2].contains("K") && ms >= 0 && ms < source.duration) {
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
        if (file.getName().toLowerCase(Locale.ROOT).endsWith(".avi")) cmd.addAll(List.of("-fflags", "+genpts"));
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
        return splitForCopy(source, timeline, ranges, folder, null);
    }

    CopyParts splitForCopy(Source source, Timeline timeline, List<Range> ranges, File folder,
                           java.util.function.LongConsumer progress) throws Exception {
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
        if (progress != null) command.addAll(List.of("-progress", "pipe:1"));
        addInput(command, source.file);
        mapSource(command, source);
        if (times.isEmpty()) {
            command.addAll(List.of("-f", source.format(), new File(folder, "part-0" + ext).getAbsolutePath()));
        } else {
            command.addAll(List.of("-f", "segment", "-segment_format", source.format(),
                    "-segment_times", String.join(",", times), "-segment_time_delta", "0.000002", "-reset_timestamps", "1",
                    new File(folder, "part-%d" + ext).getAbsolutePath()));
        }
        runWithProgress(command, progress);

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
        assembleCopy(source, parts, ranges, folder, output, null);
    }

    void assembleCopy(Source source, CopyParts parts, List<Range> ranges, File folder, File output,
                      java.util.function.LongConsumer progress) throws Exception {
        if (ranges.size() == 1) {
            Range range = ranges.get(0);
            int start = Collections.binarySearch(parts.starts, range.start);
            if (start >= 0) {
                long end = start + 1 < parts.starts.size() ? parts.starts.get(start + 1) : source.duration;
                if (end == range.end) {
                    File part = parts.files.get(start);
                    long length = Math.max(1, part.length());
                    long written = 0;
                    try (var input = Files.newInputStream(part.toPath()); var destination = Files.newOutputStream(output.toPath())) {
                        byte[] buffer = new byte[128 * 1024];
                        int size;
                        while ((size = input.read(buffer)) != -1) {
                            awaitRunning();
                            destination.write(buffer, 0, size);
                            written += size;
                            if (progress != null) progress.accept(Math.round((end - range.start) * (written / (double) length)));
                        }
                    }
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
        if (progress != null) concat.addAll(List.of("-progress", "pipe:1"));
        // Adjacent audio packets can round to the same or a slightly earlier tick.
        // Let FFmpeg fix mux timestamps while copying the original packet payloads.
        concat.remove("-xerror");
        concat.addAll(List.of("-f", "concat", "-safe", "1", "-protocol_whitelist", "file",
                "-i", selection.getAbsolutePath(), "-map", "0", "-c", "copy", "-f", source.format(), output.getAbsolutePath()));
        runWithProgress(concat, progress);
    }

    void exact(Source source, List<Range> ranges, File output) throws Exception {
        exact(source, ranges, output, null);
    }

    void exact(Source source, List<Range> ranges, File output, java.util.function.LongConsumer progress) throws Exception {
        ArrayList<String> cmd = ffmpeg();
        if (progress != null) cmd.addAll(List.of("-progress", "pipe:1"));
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
        if ("vp9".equals(source.video.codec)) cmd.addAll(List.of("-lossless", "1", "-deadline", "good", "-cpu-used", "4"));
        for (int j = 0; j < source.audio.size(); j++) {
            String codec = source.audio.get(j).codec;
            cmd.addAll(List.of("-map", "[audio" + j + "]", "-c:a:" + j, AUDIO_ENCODERS.get(codec)));
            if ("aac".equals(codec)) cmd.addAll(List.of("-q:a:" + j, "2"));
        }
        cmd.addAll(List.of("-f", source.format(), output.getAbsolutePath()));
        runWithProgress(cmd, progress);
    }

    MergePlanner.Clip probeMerge(File file, String name) throws Exception {
        JSONObject data = metadata(file);
        Source source = source(data, file, name);
        JSONArray streams = data.getJSONArray("streams");
        JSONObject video = streams.getJSONObject(source.video.index);
        int rotation = 0;
        JSONArray sideData = video.optJSONArray("side_data_list");
        if (sideData != null) {
            for (int i = 0; i < sideData.length(); i++) {
                rotation = sideData.getJSONObject(i).optInt("rotation", rotation);
            }
        }
        String properties = properties(video, List.of("field_order", "color_range", "color_space", "color_transfer",
                "color_primaries", "side_data_list"));
        // The concat demuxer inserts H.264 parameter sets at clip boundaries.
        if (!"h264".equals(source.video.codec)) properties += video.optString("extradata_hash");
        if ("avi".equals(source.format())) properties += video.optString("time_base");
        String aspect = video.optString("sample_aspect_ratio");
        if (List.of("", "N/A", "0:1").contains(aspect)) aspect = "1:1";
        MergePlanner.Video picture = new MergePlanner.Video(source.video.codec, video.optString("profile"),
                video.getInt("width"), video.getInt("height"), source.video.pixelFormat,
                aspect, rotation, properties);
        ArrayList<MergePlanner.Audio> audio = new ArrayList<>();
        for (Track track : source.audio) {
            JSONObject stream = streams.getJSONObject(track.index);
            String layout = stream.optString("channel_layout");
            String profile = stream.optString("profile");
            int channels = stream.optInt("channels");
            boolean plainAac = "aac".equals(track.codec) && "LC".equals(profile)
                    && ("mono".equals(layout) || "stereo".equals(layout));
            String parameters = plainAac ? "" : properties(stream, List.of("channel_layout", "extradata_hash", "sample_fmt"));
            audio.add(new MergePlanner.Audio(track.codec, profile, stream.optInt("sample_rate"), channels, parameters));
        }
        return new MergePlanner.Clip(source, picture, audio);
    }

    private static String properties(JSONObject stream, List<String> keys) {
        JSONArray values = new JSONArray();
        for (String key : keys) values.put(stream.optString(key));
        return values.toString();
    }

    void prepareMergePart(MergePlanner.Plan plan, MergePlanner.Part part, File output,
                          java.util.function.LongConsumer progress) throws Exception {
        Source clip = part.clip().source();
        ArrayList<String> cmd = ffmpeg();
        cmd.addAll(List.of("-progress", "pipe:1", "-filter_complex_threads", "1", "-threads", "1"));
        addInput(cmd, clip.file);
        String length = seconds(clip.duration * 1000);
        ArrayList<String> filters = new ArrayList<>();
        ArrayList<String> maps = new ArrayList<>();
        ArrayList<String> codecs = new ArrayList<>();
        if (part.reencodeVideo()) {
            int width = plan.width();
            int height = plan.height();
            String fit = "scale=w='max(2,min(" + width + ",trunc(" + height + "*dar/2)*2))'"
                    + ":h='max(2,min(" + height + ",trunc(" + width + "/dar/2)*2))'";
            filters.add("[0:" + clip.video.index + "]" + fit + ",setsar=1,format=yuv420p,pad="
                    + width + ":" + height + ":(ow-iw)/2:(oh-ih)/2[v]");
            maps.addAll(List.of("-map", "[v]"));
            codecs.addAll(List.of("-c:v", "libx264", "-threads:v", "2", "-preset", "veryfast", "-crf", "18",
                    "-profile:v", plan.profile(), "-g", "60", "-fps_mode:v", "passthrough",
                    "-enc_time_base:v", "1:1000000"));
        } else {
            maps.addAll(List.of("-map", "0:" + clip.video.index));
            codecs.addAll(List.of("-c:v", "copy"));
        }

        for (int i = 0; i < part.audio().size(); i++) {
            MergePlanner.AudioAction action = part.audio().get(i);
            if (!action.reencode()) {
                maps.addAll(List.of("-map", "0:" + clip.audio.get(i).index));
                codecs.addAll(List.of("-c:a:" + i, "copy"));
                continue;
            }
            MergePlanner.Audio target = action.output();
            String layout = target.channels() == 1 ? "mono" : "stereo";
            String audio = i < clip.audio.size()
                    ? "[0:" + clip.audio.get(i).index + "]aresample=" + target.rate()
                        + ":async=1:first_pts=0,aformat=channel_layouts=" + layout + ",apad"
                    : "anullsrc=r=" + target.rate() + ":cl=" + layout;
            filters.add(audio + ",atrim=duration=" + length + "[a" + i + "]");
            maps.addAll(List.of("-map", "[a" + i + "]"));
            codecs.addAll(List.of("-c:a:" + i, "aac", "-b:a:" + i, "192k"));
        }
        if (!filters.isEmpty()) cmd.addAll(List.of("-filter_complex", String.join(";", filters)));
        cmd.addAll(maps);
        cmd.addAll(codecs);
        cmd.addAll(List.of("-map_chapters", "-1"));
        if (List.of("mp4", "mov").contains(plan.container())) cmd.addAll(List.of("-video_track_timescale", "90000"));
        cmd.addAll(List.of("-f", plan.container(), output.getAbsolutePath()));
        runWithProgress(cmd, progress);
    }

    void joinParts(File folder, List<File> clips, String format, File output) throws Exception {
        joinParts(folder, clips, format, output, null);
    }

    void joinParts(File folder, List<File> clips, String format, File output,
                   java.util.function.LongConsumer progress) throws Exception {
        StringBuilder contents = new StringBuilder("ffconcat version 1.0\n");
        for (File clip : clips) contents.append("file '").append(clip.getName()).append("'\n");
        File list = new File(folder, "merge.ffconcat");
        Files.write(list.toPath(), contents.toString().getBytes(StandardCharsets.UTF_8));
        ArrayList<String> command = ffmpeg();
        command.remove("-xerror");
        command.addAll(List.of("-progress", "pipe:1", "-f", "concat", "-safe", "1", "-protocol_whitelist", "file",
                "-i", list.getAbsolutePath(), "-map", "0", "-map_chapters", "-1", "-c", "copy",
                "-f", format, output.getAbsolutePath()));
        runWithProgress(command, progress);
    }

    private void runWithProgress(List<String> cmd, java.util.function.LongConsumer progress) throws Exception {
        run("ffmpeg", cmd, line -> {
            if (progress != null && line.startsWith("out_time_us=") && !line.endsWith("N/A")) {
                progress.accept(Long.parseLong(line.substring("out_time_us=".length())) / 1000);
            }
        });
    }

    enum CompressionProfile {
        LOW("Faible", "veryfast", "8", "0", "0", "1"),
        NORMAL("Normal", "medium", "4", "1", "1", "1"),
        HIGH("High", "slow", "2", "2", "1", "4"),
        EXP("Exp", "veryslow", "0", "2", "1", "8");

        final String label, x264, vp9, ffv1Coder, ffv1Context, ffv1Gop;

        CompressionProfile(String label, String x264, String vp9, String ffv1Coder, String ffv1Context, String ffv1Gop) {
            this.label = label;
            this.x264 = x264;
            this.vp9 = vp9;
            this.ffv1Coder = ffv1Coder;
            this.ffv1Context = ffv1Context;
            this.ffv1Gop = ffv1Gop;
        }

        String label(boolean lossy) { return lossy && this == NORMAL ? "Medium" : label; }
    }

    record CompressionEstimate(CompressionProfile profile, long bytes, long milliseconds, boolean lossy) {
        CompressionEstimate(CompressionProfile profile, long bytes, long milliseconds) {
            this(profile, bytes, milliseconds, false);
        }
    }

    private record Quality(int h264, int vp9, int mpeg4, int stereoKbps) {}

    private static Quality quality(CompressionProfile profile) {
        return switch (profile) {
            case LOW -> new Quality(19, 23, 3, 144);
            case NORMAL -> new Quality(23, 29, 5, 104);
            case HIGH -> new Quality(27, 35, 7, 76);
            case EXP -> throw new IllegalArgumentException("Profil réservé aux anciennes tâches.");
        };
    }

    List<CompressionEstimate> estimateQuality(Source source, File folder, java.util.function.IntConsumer progress)
            throws Exception {
        long originalSize = Files.size(source.file.toPath());
        int windows = source.duration < 6_000 ? 1 : 3;
        long duration = windows == 1 ? Math.min(source.duration, 2_500) : 900;
        long sampledDuration = duration * windows;
        double scale = source.duration / (double) Math.max(1, sampledDuration);
        JSONObject details = metadata(source.file);
        ArrayList<CompressionEstimate> estimates = new ArrayList<>();
        List<CompressionProfile> profiles = List.of(CompressionProfile.LOW, CompressionProfile.NORMAL, CompressionProfile.HIGH);
        File sample = new File(folder, "estimate-quality" + source.extension.toLowerCase(Locale.ROOT));
        for (CompressionProfile profile : profiles) {
            long bytes = 0, nanos = 0;
            for (int i = 0; i < windows; i++) {
                long before = System.nanoTime();
                try {
                    encodeQuality(source, details, sample, profile, sampleStart(source, duration, windows, i), duration, null);
                    nanos += System.nanoTime() - before;
                    bytes += Files.size(sample.toPath());
                    if (bytes == 0) throw new IOException("Extrait de compression vide.");
                } catch (IOException error) {
                    checkCancelled();
                    throw new IOException("Le moteur ne peut pas mesurer ce profil pour le format ou les pistes de cette vidéo. "
                            + error.getMessage(), error);
                } finally {
                    Files.deleteIfExists(sample.toPath());
                }
                progress.accept(100 * (profile.ordinal() * windows + i + 1) / (profiles.size() * windows));
            }
            long size = Math.min(originalSize, Math.max(1, Math.round(bytes * scale)));
            // Decoding the candidate for verification adds a shorter pass after encoding.
            long time = Math.max(1_000, Math.round(nanos * scale * 1.15 / 1_000_000));
            estimates.add(new CompressionEstimate(profile, size, time, true));
        }
        return estimates;
    }

    Compression compressQuality(Source source, File folder, CompressionProfile profile,
                                java.util.function.IntConsumer progress) throws Exception {
        long originalSize = Files.size(source.file.toPath());
        File candidate = new File(folder, "compressed" + source.extension.toLowerCase(Locale.ROOT));
        boolean keep = false;
        try {
            JSONObject input = metadata(source.file);
            progress.accept(0);
            encodeQuality(source, input, candidate, profile, 0, 0,
                    milliseconds -> progress.accept(processPercent(milliseconds, source.duration, 0, 88)));
            long size = Files.size(candidate.toPath());
            if (size >= originalSize) {
                progress.accept(100);
                return new Compression(source.file, originalSize, originalSize);
            }
            Source result = probe(candidate, candidate.getName());
            verifyQualityTracks(source, result, input);
            ArrayList<String> decode = ffmpeg();
            decode.addAll(List.of("-progress", "pipe:1", "-threads", "2", "-noautorotate"));
            addInput(decode, candidate);
            decode.addAll(List.of("-map", "0:" + result.video.index, "-map", "0:a?", "-c:v", "rawvideo",
                    "-threads:v", "1", "-c:a", "pcm_s16le", "-f", "null", "-"));
            runWithProgress(decode, milliseconds -> progress.accept(processPercent(milliseconds, result.duration, 88, 11)));
            progress.accept(100);
            keep = true;
            return new Compression(candidate, originalSize, size);
        } finally {
            if (!keep) Files.deleteIfExists(candidate.toPath());
        }
    }

    private void verifyQualityTracks(Source source, Source result, JSONObject input) throws Exception {
        JSONArray before = input.getJSONArray("streams");
        JSONArray after = metadata(result.file).getJSONArray("streams");
        JSONObject originalVideo = before.getJSONObject(source.video.index);
        JSONObject resultVideo = after.getJSONObject(result.video.index);
        if (result.audio.size() != source.audio.size()
                || originalVideo.getInt("width") != resultVideo.getInt("width")
                || originalVideo.getInt("height") != resultVideo.getInt("height")
                || Math.abs(result.duration - source.duration) > 250) {
            throw new IOException("Le résultat compressé ne conserve pas la durée, la résolution ou les pistes attendues.");
        }
        for (int i = 0; i < source.audio.size(); i++) {
            if (before.getJSONObject(source.audio.get(i).index).optInt("channels")
                    != after.getJSONObject(result.audio.get(i).index).optInt("channels")) {
                throw new IOException("Le résultat compressé ne conserve pas les canaux audio.");
            }
        }
    }

    private void encodeQuality(Source source, JSONObject input, File output, CompressionProfile profile,
                               long start, long duration, java.util.function.LongConsumer progress) throws Exception {
        Quality quality = quality(profile);
        String video = ":" + source.video.index;
        String format = source.format();
        ArrayList<String> args = ffmpeg();
        args.addAll(List.of("-progress", "pipe:1", "-noautorotate", "-threads", "2"));
        if (start > 0) args.addAll(List.of("-ss", seconds(start * 1000)));
        addInput(args, source.file);
        if (duration > 0) args.addAll(List.of("-t", seconds(duration * 1000)));
        args.addAll(List.of("-map", "0", "-map_metadata", "0", "-map_chapters", duration > 0 ? "-1" : "0",
                "-c", "copy", "-pix_fmt" + video, "+" + source.video.pixelFormat, "-threads" + video, "3",
                "-fps_mode" + video, "passthrough"));
        if ("webm".equals(format)) {
            args.addAll(List.of("-c" + video, "libvpx-vp9", "-crf" + video, Integer.toString(quality.vp9),
                    "-b" + video, "0", "-deadline" + video, "good", "-cpu-used" + video, "4"));
        } else if ("avi".equals(format) && "yuv420p".equals(source.video.pixelFormat)) {
            args.addAll(List.of("-c" + video, "mpeg4", "-q" + video, Integer.toString(quality.mpeg4)));
        } else {
            args.addAll(List.of("-c" + video, "libx264", "-crf" + video, Integer.toString(quality.h264),
                    "-preset" + video, "fast"));
            if (!"avi".equals(format)) args.addAll(List.of("-enc_time_base" + video, "1:1000000"));
        }
        JSONArray streams = input.getJSONArray("streams");
        for (int i = 0; i < source.audio.size(); i++) {
            Track track = source.audio.get(i);
            JSONObject audio = streams.getJSONObject(track.index);
            int channels = Math.max(1, audio.optInt("channels", 2));
            int kbps = channels == 1 ? quality.stereoKbps * 2 / 3 : quality.stereoKbps + 28 * (channels - 2);
            long previous = audio.optLong("bit_rate", 0) / 1000;
            if (previous > 0) kbps = (int) Math.min(kbps, Math.max(24, previous));
            args.addAll(List.of("-c:" + track.index, "webm".equals(format) ? "libopus" : "aac",
                    "-b:" + track.index, kbps + "k"));
        }
        args.addAll(List.of("-f", format, output.getAbsolutePath()));
        runWithProgress(args, progress);
    }


    List<CompressionEstimate> estimateCompression(Source input, File folder) throws Exception {
        return estimateCompression(input, folder, percent -> {});
    }

    List<CompressionEstimate> estimateCompression(Source input, File folder, java.util.function.IntConsumer progress)
            throws Exception {
        long originalSize = Files.size(input.file.toPath());
        int windows = input.duration < 6_000 ? 1 : 3;
        long duration = windows == 1 ? Math.min(input.duration, 2_500) : 850;
        long sampledDuration = duration * windows;
        boolean canEncode = singleVideoTrack(input);
        ArrayList<CompressionEstimate> estimates = new ArrayList<>();
        long remuxBytes = estimateRemuxSize(input, originalSize);
        progress.accept(10);
        long remuxNanos = 0;
        long verifyNanos = 0;
        for (int i = 0; i < windows; i++) {
            File sample = new File(folder, "estimate-copy" + input.extension);
            long start = sampleStart(input, duration, windows, i);
            try {
                long before = System.nanoTime();
                compressionCandidate(input, sample, null, 0, start, duration, null);
                remuxNanos += System.nanoTime() - before;
                before = System.nanoTime();
                decodedFingerprint(probe(sample, sample.getName()), null);
                verifyNanos += System.nanoTime() - before;
            } catch (IOException | org.json.JSONException error) {
                checkCancelled();
                // A short remux can start between keyframes or have no audio samples.
            } finally {
                Files.deleteIfExists(sample.toPath());
            }
            progress.accept(10 + 10 * (i + 1) / windows);
        }
        for (CompressionProfile profile : CompressionProfile.values()) {
            long bytes = remuxBytes;
            long encodeNanos = 0;
            boolean usable = canEncode;
            if (canEncode) {
                long encodedBytes = 0;
                for (int i = 0; i < windows; i++) {
                    File sample = new File(folder, "estimate-encode" + input.extension);
                    long before = System.nanoTime();
                    try {
                        compressionCandidate(input, sample, profile, 0,
                                sampleStart(input, duration, windows, i), duration, null);
                        encodedBytes += Files.size(sample.toPath());
                    } catch (IOException | org.json.JSONException error) {
                        checkCancelled();
                        usable = false;
                    } finally {
                        encodeNanos += System.nanoTime() - before;
                        Files.deleteIfExists(sample.toPath());
                    }
                    progress.accept(20 + 20 * profile.ordinal() + 20 * (i + 1) / windows);
                    if (!usable) break;
                }
                if (usable) bytes = Math.min(bytes,
                        Math.round(encodedBytes * (input.duration / (double) Math.max(1, sampledDuration))));
            }
            double scale = input.duration / (double) Math.max(1, sampledDuration);
            long size = Math.max(1, bytes);
            // Full work includes source verification, the two candidate attempts and result verification.
            long time = Math.max(1_000, Math.round((remuxNanos + encodeNanos
                    + verifyNanos * (usable ? 3 : 2)) * scale / 1_000_000));
            estimates.add(new CompressionEstimate(profile, size, time));
            progress.accept(20 + 20 * (profile.ordinal() + 1));
        }
        return estimates;
    }

    private long estimateRemuxSize(Source input, long originalSize) throws Exception {
        ArrayList<String> command = new ArrayList<>(List.of("-v", "error"));
        command.addAll(INPUT);
        command.addAll(List.of("-show_packets", "-show_entries", "packet=size", "-of", "csv=p=0",
                input.file.getAbsolutePath()));
        long[] totals = new long[2];
        try {
            run("ffprobe", command, row -> {
                if (row.isEmpty() || !Character.isDigit(row.charAt(0))) return;
                int comma = row.indexOf(',');
                totals[0] += Long.parseLong(comma < 0 ? row : row.substring(0, comma));
                totals[1]++;
            });
        } catch (IOException error) {
            checkCancelled();
            return originalSize;
        }
        if (totals[1] == 0) return originalSize;
        int packetOverhead = "avi".equals(input.format()) ? 32 : 16;
        return Math.min(originalSize, totals[0] + totals[1] * packetOverhead + 4096);
    }

    private static long sampleStart(Source input, long duration, int windows, int index) {
        if (windows == 1) return 0;
        return Math.round((input.duration - duration) * (0.12 + 0.38 * index));
    }

    record Compression(File file, long originalBytes, long resultBytes) {
        boolean savedSpace() { return resultBytes < originalBytes; }
    }

    Compression compressLosslessly(Source input, File folder, java.util.function.IntConsumer progress) throws Exception {
        return compressLosslessly(input, folder, CompressionProfile.NORMAL, progress);
    }

    Compression compressLosslessly(Source input, File folder, CompressionProfile profile,
                                   java.util.function.IntConsumer progress) throws Exception {
        long originalSize = Files.size(input.file.toPath());
        progress.accept(0);
        List<String> reference;
        try {
            reference = decodedFingerprint(input, milliseconds ->
                    progress.accept(processPercent(milliseconds, input.duration, 0, 25)));
        } catch (IOException error) {
            checkCancelled();
            throw new IOException("Impossible de décoder entièrement la vidéo. Un fichier corrompu ou un codec incompatible empêche la vérification.", error);
        }

        File best = input.file;
        long bestSize = originalSize;
        for (boolean losslessEncode : new boolean[]{false, true}) {
            File candidate = new File(folder, (losslessEncode ? "lossless" : "remux") + input.extension.toLowerCase(Locale.ROOT));
            try {
                compressionCandidate(input, candidate, losslessEncode ? profile : null, bestSize, 0, 0,
                        milliseconds -> progress.accept(processPercent(milliseconds, input.duration, losslessEncode ? 42 : 25,
                                losslessEncode ? 40 : 10)));
                long size = Files.size(candidate.toPath());
                if (size >= bestSize) continue;
                Source encoded = probe(candidate, candidate.getName());
                if (encoded.audio.size() != input.audio.size()
                        || !presentation(input).equals(presentation(encoded))) continue;
                if (!reference.equals(decodedFingerprint(encoded,
                        milliseconds -> progress.accept(processPercent(milliseconds, input.duration,
                                losslessEncode ? 82 : 35, losslessEncode ? 17 : 7))))) continue;
                if (!best.equals(input.file)) Files.delete(best.toPath());
                best = candidate;
                bestSize = size;
            } catch (IOException | org.json.JSONException error) {
                // A candidate can be truncated by the size limit or rejected by its muxer.
                checkCancelled();
            } finally {
                if (!candidate.equals(best)) Files.deleteIfExists(candidate.toPath());
            }
        }
        progress.accept(100);
        return new Compression(best, originalSize, bestSize);
    }

    static int processPercent(long milliseconds, long duration, int start, int span) {
        return start + (int) (span * Math.min(1, Math.max(0, milliseconds / (double) Math.max(1, duration))));
    }

    private List<String> presentation(Source video) throws Exception {
        JSONObject data = metadata(video.file);
        JSONArray streams = data.getJSONArray("streams");
        ArrayList<String> result = new ArrayList<>();
        for (int i = 0; i < streams.length(); i++) {
            JSONObject stream = streams.getJSONObject(i);
            result.add(properties(stream, List.of("codec_type", "width", "height", "pix_fmt",
                    "sample_aspect_ratio", "color_range", "color_space", "color_transfer", "color_primaries",
                    "sample_rate", "channels", "side_data_list")));
        }
        return result;
    }

    private List<String> decodedFingerprint(Source source, java.util.function.LongConsumer progress) throws Exception {
        ArrayList<String> command = ffmpeg();
        command.addAll(List.of("-progress", "pipe:1", "-copyts", "-noautorotate", "-threads", "2"));
        addInput(command, source.file);
        command.addAll(List.of("-map", "0:" + source.video.index));
        for (Track audio : source.audio) command.addAll(List.of("-map", "0:" + audio.index));
        command.addAll(List.of("-c:v", "rawvideo", "-threads:v", "1", "-pix_fmt", "+" + source.video.pixelFormat,
                "-fps_mode:v", "passthrough", "-enc_time_base:v", "1:1000000", "-c:a", "pcm_f64le",
                "-f", "framehash", "-hash", "sha256", "-"));
        ArrayList<java.security.MessageDigest> streams = new ArrayList<>();
        for (int i = 0; i <= source.audio.size(); i++) streams.add(java.security.MessageDigest.getInstance("SHA-256"));
        long[] rows = new long[streams.size()];
        run("ffmpeg", command, line -> {
            if (progress != null && line.startsWith("out_time_us=") && !line.endsWith("N/A")) {
                progress.accept(Long.parseLong(line.substring("out_time_us=".length())) / 1000);
                return;
            }
            if (line.isEmpty() || !Character.isDigit(line.charAt(0))) return;
            int separator = line.indexOf(',');
            if (separator <= 0) return;
            int index = Integer.parseInt(line.substring(0, separator).trim());
            if (index >= streams.size()) return;
            String[] fields = line.split(",");
            if (fields.length < 6) return;
            rows[index]++;
            String fingerprint = fields[2].trim() + "," + fields[3].trim() + "," + fields[4].trim()
                    + "," + fields[5].trim() + "\n";
            streams.get(index).update(fingerprint.getBytes(StandardCharsets.UTF_8));
        });
        ArrayList<String> result = new ArrayList<>();
        for (int i = 0; i < streams.size(); i++) {
            if (rows[i] == 0) throw new IOException("Piste vidéo ou audio vide.");
            result.add(rows[i] + ":" + java.util.Base64.getEncoder().encodeToString(streams.get(i).digest()));
        }
        return result;
    }

    void videoFrameHashes(Source source, java.util.function.LongConsumer progress,
                          java.util.function.BiConsumer<Long, String> consume) throws Exception {
        ArrayList<String> command = ffmpeg();
        command.addAll(List.of("-progress", "pipe:1", "-copyts", "-noautorotate", "-threads", "2"));
        addInput(command, source.file);
        command.addAll(List.of("-map", "0:" + source.video.index, "-c:v", "rawvideo", "-threads:v", "1",
                "-pix_fmt", "+" + source.video.pixelFormat, "-fps_mode:v", "passthrough",
                "-enc_time_base:v", "1:1000000", "-f", "framehash", "-hash", "sha256", "-"));
        run("ffmpeg", command, line -> {
            if (progress != null && line.startsWith("out_time_us=") && !line.endsWith("N/A")) {
                progress.accept((Long.parseLong(line.substring("out_time_us=".length())) - source.offsetUs) / 1000);
            } else if (!line.isEmpty() && Character.isDigit(line.charAt(0))) {
                String[] fields = line.split(",");
                if (fields.length >= 6) consume.accept(Long.parseLong(fields[2].trim()) - source.offsetUs, fields[5].trim());
            }
        });
    }

    private boolean singleVideoTrack(Source source) throws Exception {
        JSONArray streams = metadata(source.file).getJSONArray("streams");
        int videoCount = 0;
        for (int i = 0; i < streams.length(); i++) {
            if ("video".equals(streams.getJSONObject(i).optString("codec_type"))) videoCount++;
        }
        return videoCount == 1;
    }

    private void compressionCandidate(Source source, File candidate, CompressionProfile profile,
                                      long sizeLimit, long sampleStart, long sampleDuration,
                                      java.util.function.LongConsumer progress) throws Exception {
        ArrayList<String> command = ffmpeg();
        command.addAll(List.of("-progress", "pipe:1", "-noautorotate", "-threads", "2"));
        if (sampleDuration == 0) command.add("-copyts");
        else if (sampleStart > 0) command.addAll(List.of("-ss", seconds(sampleStart * 1000)));
        addInput(command, source.file);
        if (sampleDuration > 0) command.addAll(List.of("-t", seconds(sampleDuration * 1000)));
        command.addAll(List.of("-map", "0", "-map_metadata", "0", "-c", "copy"));
        if (sampleDuration == 0) command.addAll(List.of("-map_chapters", "0"));
        if (profile != null) {
            if (sampleDuration == 0 && !singleVideoTrack(source)) throw new IOException("Plusieurs flux d’image.");
            command.addAll(List.of("-pix_fmt", "+" + source.video.pixelFormat, "-fps_mode:v", "passthrough", "-threads:v", "3"));
            switch (source.format()) {
                case "webm" -> command.addAll(List.of("-c:v", "libvpx-vp9", "-lossless", "1",
                        "-deadline", "good", "-cpu-used", profile.vp9));
                case "avi", "matroska" -> command.addAll(List.of("-c:v", "ffv1", "-level", "3", "-coder",
                        profile.ffv1Coder, "-context", profile.ffv1Context, "-g", profile.ffv1Gop));
                default -> command.addAll(List.of("-c:v", "libx264", "-qp", "0", "-preset", profile.x264,
                        "-enc_time_base:v", "1:1000000"));
            }
            if (sizeLimit > 0) command.addAll(List.of("-fs", Long.toString(sizeLimit)));
        }
        command.addAll(List.of("-f", source.format(), candidate.getAbsolutePath()));
        runWithProgress(command, progress);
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
