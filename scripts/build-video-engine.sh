#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
build=${VIDEO_ENGINE_BUILD_DIR:-"$root/.engine"}
ndk=${ANDROID_NDK_HOME:-"${ANDROID_HOME:?Définissez ANDROID_HOME ou ANDROID_NDK_HOME}/ndk/28.2.13676358"}
bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
cc="$bin/aarch64-linux-android29-clang"
ffmpeg=8.1.4
vpx=1.17.0
opus=1.5.2
x264=b35605ace3ddf7c1a5d67a2eb553f034aef41d55
mkdir -p "$build"/{sources,work,prefix,pgp} "$root/android/jniLibs/arm64-v8a"
build=$(cd "$build" && pwd)
"$cc" -shared -fPIC -Wl,-z,max-page-size=16384 "$root/android/storage_date.c" -o "$root/android/jniLibs/arm64-v8a/libstoragedate.so"
chmod 700 "$build/pgp"
fetch() {
  local name=$1 url=$2
  if [[ ! -s "$build/sources/$name" ]]; then
    curl -fsSL --retry 2 -o "$build/sources/$name.part" "$url"
    mv "$build/sources/$name.part" "$build/sources/$name"
  fi
}
fetch "ffmpeg-$ffmpeg.tar.xz" "https://ffmpeg.org/releases/ffmpeg-$ffmpeg.tar.xz"
fetch "ffmpeg-$ffmpeg.tar.xz.asc" "https://ffmpeg.org/releases/ffmpeg-$ffmpeg.tar.xz.asc"
fetch ffmpeg-release.asc https://ffmpeg.org/ffmpeg-devel.asc
fetch "x264-$x264.tar.gz" "https://code.videolan.org/videolan/x264/-/archive/$x264/x264-$x264.tar.gz"

fetch "libvpx-$vpx.tar.gz" "https://codeload.github.com/webmproject/libvpx/tar.gz/refs/tags/v$vpx"
fetch "opus-$opus.tar.gz" "https://downloads.xiph.org/releases/opus/opus-$opus.tar.gz"

gpg --no-autostart --homedir "$build/pgp" --batch --import "$build/sources/ffmpeg-release.asc"
gpg --no-autostart --homedir "$build/pgp" --batch --verify "$build/sources/ffmpeg-$ffmpeg.tar.xz.asc" "$build/sources/ffmpeg-$ffmpeg.tar.xz"
(cd "$build/sources" && sha256sum --check "$root/android/upstream.sha256")

tar --no-same-owner -xf "$build/sources/x264-$x264.tar.gz" -C "$build/work"
tar --no-same-owner -xf "$build/sources/ffmpeg-$ffmpeg.tar.xz" -C "$build/work"
tar --no-same-owner -xf "$build/sources/libvpx-$vpx.tar.gz" -C "$build/work"
tar --no-same-owner -xf "$build/sources/opus-$opus.tar.gz" -C "$build/work"
(
  cd "$build/work/opus-$opus"
  CC="$cc" AR="$bin/llvm-ar" RANLIB="$bin/llvm-ranlib" \
    ./configure --host=aarch64-linux-android --prefix="$build/prefix" --enable-static --disable-shared \
    --with-pic --disable-doc --disable-extra-programs
  make -j"${VIDEO_ENGINE_JOBS:-4}"
  make install
)
(
  cd "$build/work/libvpx-$vpx"
  CC="$cc" CXX="$bin/aarch64-linux-android29-clang++" AS="$cc" LD="$cc" AR="$bin/llvm-ar" \
    STRIP="$bin/llvm-strip" NM="$bin/llvm-nm" \
    ./configure --target=arm64-android-gcc --prefix="$build/prefix" --enable-pic --enable-vp9-highbitdepth \
    --disable-examples --disable-unit-tests --disable-tools --disable-docs --disable-vp8 --disable-vp9-decoder \
    --disable-neon-dotprod --disable-neon-i8mm --disable-sve --disable-sve2
  make -j"${VIDEO_ENGINE_JOBS:-4}"
  make install
)
(
  cd "$build/work/x264-$x264"
  CC="$cc" AS="$cc" AR="$bin/llvm-ar" RANLIB="$bin/llvm-ranlib" STRIP="$bin/llvm-strip" \
    ./configure --prefix="$build/prefix" --host=aarch64-linux-android --cross-prefix="$bin/llvm-" \
    --enable-static --enable-pic --disable-cli --disable-opencl
  make -j"${VIDEO_ENGINE_JOBS:-4}"
  make install
)
(
  cd "$build/work/ffmpeg-$ffmpeg"
  PKG_CONFIG_PATH="$build/prefix/lib/pkgconfig" ./configure \
    --target-os=android --arch=aarch64 --cpu=armv8-a --enable-cross-compile \
    --cc="$cc" --ld="$cc" --as="$cc" --ar="$bin/llvm-ar" --nm="$bin/llvm-nm" \
    --ranlib="$bin/llvm-ranlib" --strip="$bin/llvm-strip" \
    --extra-cflags="-fPIE" --extra-ldflags="-pie -Wl,-z,max-page-size=16384" \
    --enable-gpl --enable-libx264 --enable-libvpx --enable-libopus --enable-pic --enable-static --disable-shared \
    --disable-debug --disable-doc --disable-avdevice --disable-network --disable-autodetect \
    --disable-symver --pkg-config-flags=--static --disable-everything \
    --enable-protocol=file,pipe --enable-demuxer=mov,matroska,avi,concat \
    --enable-muxer=mp4,mov,matroska,webm,avi,segment,null,framehash \
    --enable-decoder=h264,hevc,vp8,vp9,ffv1,prores,mpeg4,mpeg2video,mjpeg,h263,h263p,msmpeg4v2,msmpeg4v3,dvvideo,rawvideo,huffyuv,utvideo,wmv1,wmv2,wmv3,aac,mp3,opus,vorbis,flac,alac,ac3,eac3,dca,pcm_u8,pcm_s8,adpcm_ima_wav,adpcm_ms,pcm_f64le,pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,pcm_s16be,pcm_s24be \
    --enable-parser=h264,hevc,vp8,vp9,av1,aac,mpegaudio,opus,vorbis,flac,ac3 \
    --enable-bsf=h264_mp4toannexb,hevc_mp4toannexb,aac_adtstoasc,extract_extradata \
    --enable-encoder=libx264,libvpx_vp9,libopus,mpeg4,rawvideo,pcm_f64le,ffv1,aac,flac,alac,pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,pcm_s16be,pcm_s24be \
    --enable-filter=format,aformat,null,anull,anullsrc,fps,pad,setsar,scale,setpts,asetpts,trim,atrim,aresample,apad,concat,transpose,hflip,vflip,rotate,crop
  make -j"${VIDEO_ENGINE_JOBS:-4}" ffmpeg ffprobe
  install -m 755 ffmpeg "$root/android/jniLibs/arm64-v8a/libsegmenterffmpeg.so"
  install -m 755 ffprobe "$root/android/jniLibs/arm64-v8a/libsegmenterffprobe.so"
  cp COPYING.GPLv2 "$root/app/src/main/assets/FFmpeg-COPYING.GPLv2"
)
cp "$build/work/x264-$x264/COPYING" "$root/app/src/main/assets/x264-COPYING"
cp "$build/work/libvpx-$vpx/LICENSE" "$root/app/src/main/assets/libvpx-LICENSE"
cp "$build/work/libvpx-$vpx/PATENTS" "$root/app/src/main/assets/libvpx-PATENTS"
cp "$build/work/opus-$opus/COPYING" "$root/app/src/main/assets/Opus-COPYING"
