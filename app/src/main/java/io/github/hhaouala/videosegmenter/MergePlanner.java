package io.github.hhaouala.videosegmenter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;

final class MergePlanner {
    record Video(String codec, String profile, int width, int height, String pixelFormat,
                 String aspect, int rotation, String parameters) {
        String x264Profile() {
            if (!"h264".equals(codec) || !"yuv420p".equals(pixelFormat) || rotation != 0
                    || !("1:1".equals(aspect) || aspect.isEmpty())
                    || (width & 1) != 0 || (height & 1) != 0) return null;
            return switch (profile) {
                case "Constrained Baseline" -> "baseline";
                case "Main" -> "main";
                case "High" -> "high";
                default -> null;
            };
        }
    }

    record Audio(String codec, String profile, int rate, int channels, String parameters) {
        boolean canEncode() {
            return "aac".equals(codec) && "LC".equals(profile)
                    && List.of(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 64000, 88200, 96000).contains(rate)
                    && (channels == 1 || channels == 2);
        }
    }

    record Clip(VideoEngine.Source source, Video video, List<Audio> audio) {}
    record AudioAction(Audio output, boolean reencode) {}
    record Part(Clip clip, boolean reencodeVideo, List<AudioAction> audio) {
        boolean converts() { return reencodeVideo || audio.stream().anyMatch(AudioAction::reencode); }
    }

    record Plan(List<Part> parts, int width, int height, String profile, String container, String extension,
                String videoCodec, List<Audio> audio, int videoConversions, int audioOnlyConversions) {
        int conversionCount() { return videoConversions + audioOnlyConversions; }
    }

    static Plan plan(List<Clip> clips) {
        Clip first = clips.get(0);
        Video target = first.video;
        boolean sameVideo = clips.stream().allMatch(clip -> clip.video.equals(first.video));
        String profile = "";
        if (!sameVideo) {
            Map<Video, Long> weights = new LinkedHashMap<>();
            for (Clip clip : clips) {
                if (clip.video.x264Profile() != null) weights.merge(clip.video, clip.source.duration(), Long::sum);
            }
            target = weights.entrySet().stream().max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey).orElse(null);
            profile = target == null ? "high" : target.x264Profile();
        }
        int width = target != null ? target.width : first.video.width;
        int height = target != null ? target.height : first.video.height;
        if (target == null) {
            if (Math.abs(first.video.rotation) % 180 == 90) {
                width = first.video.height;
                height = first.video.width;
            }
            double scale = Math.min(1, 1920.0 / Math.max(width, height));
            width = Math.max(2, (int) (width * scale / 2) * 2);
            height = Math.max(2, (int) (height * scale / 2) * 2);
        }

        int trackCount = clips.stream().mapToInt(clip -> clip.audio.size()).max().orElse(0);
        ArrayList<Audio> audio = new ArrayList<>();
        for (int index = 0; index < trackCount; index++) {
            Audio firstTrack = index < first.audio.size() ? first.audio.get(index) : null;
            final int track = index;
            boolean sameAudio = firstTrack != null && clips.stream().allMatch(clip ->
                    track < clip.audio.size() && firstTrack.equals(clip.audio.get(track)));
            if (sameAudio) {
                audio.add(firstTrack);
                continue;
            }
            Map<Audio, Long> weights = new LinkedHashMap<>();
            for (Clip clip : clips) {
                if (track >= clip.audio.size()) continue;
                Audio candidate = clip.audio.get(track);
                if (candidate.canEncode()) weights.merge(candidate, clip.source.duration(), Long::sum);
            }
            audio.add(weights.entrySet().stream().max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey).orElse(new Audio("aac", "LC", 48000, 2, "")));
        }

        ArrayList<Part> parts = new ArrayList<>();
        int videoConversions = 0;
        int audioOnlyConversions = 0;
        for (Clip clip : clips) {
            boolean reencodeVideo = !clip.video.equals(target);
            ArrayList<AudioAction> tracks = new ArrayList<>();
            for (int i = 0; i < audio.size(); i++) {
                tracks.add(new AudioAction(audio.get(i), i >= clip.audio.size() || !audio.get(i).equals(clip.audio.get(i))));
            }
            Part part = new Part(clip, reencodeVideo, tracks);
            parts.add(part);
            if (reencodeVideo) videoConversions++;
            else if (part.converts()) audioOnlyConversions++;
        }

        String codec = target == null ? "h264" : target.codec;
        String container = first.source.format();
        String extension = first.source.extension();
        if (videoConversions + audioOnlyConversions > 0) {
            boolean mp4 = ("h264".equals(codec) || "hevc".equals(codec))
                    && audio.stream().allMatch(track -> "aac".equals(track.codec));
            container = mp4 ? "mp4" : "matroska";
            extension = mp4 ? ".mp4" : ".mkv";
        }
        return new Plan(parts, width, height, profile, container, extension, codec, audio, videoConversions, audioOnlyConversions);
    }
}
