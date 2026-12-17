#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
sdk="${ANDROID_HOME:?Définissez ANDROID_HOME}"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
ln -s "$(command -v ffmpeg)" "$work/libsegmenterffmpeg.so"
ln -s "$(command -v ffprobe)" "$work/libsegmenterffprobe.so"
javac --release 17 -cp "$sdk/platforms/android-35/android.jar" -d "$work" \
  "$root/app/src/main/java/io/github/hhaouala/videosegmenter/VideoEngine.java" \
  "$root/app/src/main/java/io/github/hhaouala/videosegmenter/MergePlanner.java" \
  "$root/app/src/main/java/io/github/hhaouala/videosegmenter/ExportCuts.java" \
  "$root/app/src/main/java/io/github/hhaouala/videosegmenter/SegmentExports.java" "$root/test/VideoEngineTest.java"
ffmpeg -v error -f lavfi -i testsrc2=s=160x96:r=25:d=6 \
  -f lavfi -i sine=frequency=440:sample_rate=48000:duration=6 \
  -f lavfi -i sine=frequency=660:sample_rate=48000:duration=6 \
  -map 0:v -map 1:a -map 2:a -c:v libx264 -g 25 -sc_threshold 0 -c:a aac "$work/test.mp4"
ffmpeg -v error -f lavfi -i testsrc2=s=160x96:r=25:d=4 \
  -f lavfi -i sine=sample_rate=48000:duration=4 \
  -c:v libvpx-vp9 -g 25 -threads:v 2 -c:a libopus "$work/test.webm"
ffmpeg -v error -f lavfi -i testsrc2=s=96x64:r=10:d=62.3 \
  -f lavfi -i sine=sample_rate=48000:duration=62.3 \
  -c:v libx264 -g 50 -sc_threshold 0 -threads:v 2 -c:a aac "$work/long.mp4"
ffmpeg -v error -f lavfi -i testsrc2=s=64x96:r=24:d=2 -c:v mpeg4 -an "$work/varied.mov"
ffmpeg -v error -i "$work/long.mp4" -t 2 -map 0:v:0 -c copy "$work/soundless.mp4"
java -cp "$work:$sdk/platforms/android-35/android.jar" io.github.hhaouala.videosegmenter.VideoEngineTest "$work"

python3 - "$work" <<'PY'
from pathlib import Path
import json
import subprocess
import sys

work = Path(sys.argv[1])

def hashes(name):
    value = subprocess.check_output(
        ['ffmpeg', '-v', 'error', '-i', work / name, '-map', '0:v:0', '-f', 'framemd5', '-'],
        text=True,
    )
    return [line.rsplit(',', 1)[-1].strip() for line in value.splitlines() if line.startswith('0,')]

source = hashes('test.mp4')
assert hashes('copy.mp4') == source[100:125] + source[:25]
assert hashes('exact.mp4') == source[103:122] + source[7:18]
def video_packets(name):
    # Container conversion may add H.264 parameter sets at join points.
    # Compare the encoded picture slices after dropping those headers.
    value = subprocess.check_output(
        ['ffmpeg', '-v', 'error', '-i', work / name, '-map', '0:v:0', '-c', 'copy',
         '-bsf:v', 'h264_mp4toannexb,filter_units=pass_types=1-5', '-f', 'framehash', '-hash', 'sha256', '-'],
        text=True,
    )
    return [line.rsplit(',', 1)[-1].strip() for line in value.splitlines() if line.startswith('0,')]

packets = video_packets('test.mp4')
assert video_packets('copy.mp4') == packets[100:125] + packets[:25]
print('Une sélection donne un segment. Copie précise aux images clés et refus hors images clés vérifiés.')
for mode in ('copy.mp4', 'exact.mp4'):
    result = json.loads(subprocess.check_output(
        ['ffprobe', '-v', 'error', '-show_entries', 'stream=codec_name', '-of', 'json', work / mode],
        text=True,
    ))
    assert [track['codec_name'] for track in result['streams']] == ['h264', 'aac', 'aac']
webm = hashes('test.webm')
assert hashes('copy.webm') == webm[25:75] + webm[:25]
for prefix in ('auto', 'auto-exact'):
    actual = []
    for i in range(3):
        part = f'{prefix}-{i}.mp4'
        actual.extend(hashes(part))
        result = json.loads(subprocess.check_output(
            ['ffprobe', '-v', 'error', '-show_entries', 'format=duration:stream=codec_name', '-of', 'json', work / part],
            text=True,
        ))
        assert [track['codec_name'] for track in result['streams']] == ['h264', 'aac']
        assert 0 < float(result['format']['duration']) <= 29
    assert actual == hashes('long.mp4'), (prefix, len(actual))
assert hashes('merged.mp4') == hashes('auto-2.mp4') + hashes('auto-0.mp4') + hashes('auto-1.mp4')
merged = json.loads(subprocess.check_output(
    ['ffprobe', '-v', 'error', '-show_entries', 'stream=codec_name', '-of', 'json', work / 'merged.mp4'], text=True,
))
assert [track['codec_name'] for track in merged['streams']] == ['h264', 'aac']
assert hashes('normalized-voiced.mp4') == hashes('long.mp4')
assert hashes('normalized-padded.mp4') == hashes('soundless.mp4')
assert hashes('normalized-merge.mp4') == hashes('normalized-silent.mp4') + hashes('normalized-voiced.mp4') + hashes('normalized-padded.mp4')
for part in ('normalized-voiced.mp4', 'normalized-silent.mp4', 'normalized-merge.mp4'):
    result = json.loads(subprocess.check_output(
        ['ffprobe', '-v', 'error', '-show_streams', '-of', 'json', work / part], text=True,
    ))
    video, audio = result['streams']
    assert (video['codec_name'], video['width'], video['height']) == ('h264', 96, 64)
    assert (audio['codec_name'], audio['channels'], audio['sample_rate']) == ('aac', 1, '48000')
print('Découpe, fusion directe et conversion de formats, dimensions et pistes audio différents vérifiées.')
PY

if [[ -n "${SEGMENTER_JSON_JAR:-}" ]]; then
  json=$(readlink -f "$SEGMENTER_JSON_JAR")
  javac --release 17 -cp "$work:$json" -d "$work" "$root/test/CompressionTest.java"
  ffmpeg -v error -f lavfi -i testsrc2=s=192x128:r=25:d=3 -f lavfi -i sine=sample_rate=48000:duration=3 \
    -c:v rawvideo -vtag I420 -c:a pcm_s16le "$work/large.avi"
  ffmpeg -v error -f lavfi -i testsrc2=s=192x128:r=25:d=3 -f lavfi -i sine=sample_rate=48000:duration=3 \
    -c:v libx264 -preset ultrafast -qp 0 -c:a aac -moov_size 300000 "$work/large.mp4"
  ffmpeg -v error -f lavfi -i testsrc2=s=192x128:r=25:d=3 -f lavfi -i sine=sample_rate=48000:duration=3 \
    -c:v libvpx-vp9 -lossless 1 -deadline realtime -cpu-used 8 -c:a libopus -reserve_index_space 150000 "$work/large.webm"
  ffmpeg -v error -f lavfi -i testsrc2=s=64x64:r=10:d=1 -c:v libaom-av1 -cpu-used 8 -an "$work/unsupported.mp4"
  printf '%s\n' 'données invalides' > "$work/corrupt.mp4"
  java -cp "$work:$json" io.github.hhaouala.videosegmenter.CompressionTest "$work"
fi

if [[ -n "${SEGMENTER_JSON_JAR:-}" ]]; then
  python3 - "$work" <<'PY3'
from pathlib import Path
import re
import subprocess
import sys

work = Path(sys.argv[1])
def decoded_frames(path):
    return int(subprocess.check_output(
        ["ffprobe", "-v", "error", "-count_frames", "-select_streams", "v:0", "-show_entries",
         "stream=nb_read_frames", "-of", "csv=p=0", path], text=True,
    ))

for ext in (".avi", ".mp4", ".webm"):
    before = work / ("large" + ext)
    count = decoded_frames(before)
    for profile in ("LOW", "NORMAL", "HIGH"):
        after = work / (profile + ext)
        assert decoded_frames(after) == count, (ext, profile)
        log = subprocess.check_output(
            ["ffmpeg", "-v", "info", "-i", before, "-i", after,
             "-lavfi", "[0:v]settb=1/25,setpts=N[a];[1:v]settb=1/25,setpts=N[b];[a][b]psnr",
             "-an", "-f", "null", "-"], stderr=subprocess.STDOUT, text=True,
        )
        psnr = float(re.findall(r"average:([0-9.]+)", log)[-1])
        assert psnr >= 30, (ext, profile, psnr)
        print(f"{ext} {profile} : PSNR {psnr:.1f} dB sur le test synthétique")
PY3
fi
