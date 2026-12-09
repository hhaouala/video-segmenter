#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
sdk="${ANDROID_HOME:?Définissez ANDROID_HOME}"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
ln -s "$(command -v ffmpeg)" "$work/libsegmenterffmpeg.so"
ln -s "$(command -v ffprobe)" "$work/libsegmenterffprobe.so"
javac --release 17 -cp "$sdk/platforms/android-35/android.jar" -d "$work" \
  "$root/app/src/main/java/io/github/hhaouala/videosegmenter/VideoEngine.java" "$root/test/VideoEngineTest.java"
ffmpeg -v error -f lavfi -i testsrc2=s=160x96:r=25:d=6 \
  -f lavfi -i sine=frequency=440:sample_rate=48000:duration=6 \
  -f lavfi -i sine=frequency=660:sample_rate=48000:duration=6 \
  -map 0:v -map 1:a -map 2:a -c:v libx264 -g 25 -sc_threshold 0 -c:a aac "$work/test.mp4"
ffmpeg -v error -f lavfi -i testsrc2=s=160x96:r=25:d=4 \
  -f lavfi -i sine=sample_rate=48000:duration=4 \
  -c:v libvpx-vp9 -g 25 -threads:v 2 -c:a libopus "$work/test.webm"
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
for mode in ('copy.mp4', 'exact.mp4'):
    result = json.loads(subprocess.check_output(
        ['ffprobe', '-v', 'error', '-show_entries', 'stream=codec_name', '-of', 'json', work / mode],
        text=True,
    ))
    assert [track['codec_name'] for track in result['streams']] == ['h264', 'aac', 'aac']
webm = hashes('test.webm')
assert hashes('copy.webm') == webm[25:75] + webm[:25]
print('Coupes, ordre, images décodées et codecs MP4 et WebM vérifiés.')
PY
