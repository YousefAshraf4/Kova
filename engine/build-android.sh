#!/usr/bin/env bash
# Builds the ffmpeg engine that ships in the Android app as lib/<abi>/libffmpeg.so.
# It is a standalone executable. The .so name is what makes Android unpack it to a
# directory that apps may execute from.
#
# usage: build-android.sh <arm64-v8a|x86_64> <source dir> <output dir>
#   ANDROID_NDK  path of the NDK (r28 or newer, for 16 KB pages by default)
# The source dir holds: ffmpeg x264 x265 vpx opus dav1d svt zimg vmaf (see engine/README.md).
set -euo pipefail
SELF=$(realpath "$0")
ABI=$1; SRC=$(realpath "$2"); OUT=$(realpath -m "$3"); JOBS=${JOBS:-$(nproc)}
API=26
case $ABI in
  arm64-v8a) TRIPLE=aarch64-linux-android; ARCH=aarch64; CPU=armv8-a; VPX=arm64-android-gcc;;
  x86_64)    TRIPLE=x86_64-linux-android;  ARCH=x86_64;  CPU=x86-64;  VPX=x86_64-android-gcc;;
  *) echo "unsupported ABI $ABI"; exit 1;;
esac
TC=$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64
export CC=$TC/bin/$TRIPLE$API-clang CXX=$TC/bin/$TRIPLE$API-clang++
export AR=$TC/bin/llvm-ar RANLIB=$TC/bin/llvm-ranlib STRIP=$TC/bin/llvm-strip NM=$TC/bin/llvm-nm LD=$CC
WORK=$OUT/work-$ABI; PFX=$WORK/prefix; mkdir -p "$PFX/lib/pkgconfig"
export PKG_CONFIG_LIBDIR=$PFX/lib/pkgconfig PKG_CONFIG_PATH=
CXXLIBS="-lc++_static -lc++abi"
CF="-O3 -fPIC -ffunction-sections -fdata-sections"
CMAKE=(cmake -G Ninja -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake"
  -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-$API -DCMAKE_BUILD_TYPE=Release
  -DCMAKE_INSTALL_PREFIX="$PFX" -DCMAKE_POLICY_VERSION_MINIMUM=3.5 -DBUILD_SHARED_LIBS=OFF)
dir(){ mkdir -p "$WORK/$1"; cd "$WORK/$1"; }
step(){ [ -e "$WORK/.done-$1" ] || { echo "== $1"; 
  # Not `( ... ) || ...`: that would switch off `set -e` inside the subshell.
  set +e; ( set -e; "build_$1" ) >"$WORK/$1.log" 2>&1; local rc=$?; set -e
  [ $rc = 0 ] || { tail -8 "$WORK/$1.log" | cut -c1-300; exit 1; }; touch "$WORK/.done-$1"; }; }

build_x264(){ dir x264; AS=$([ $ARCH = x86_64 ] && echo nasm || echo "$CC") \
  "$SRC/x264/configure" --prefix="$PFX" --host=$TRIPLE --enable-static --enable-pic --disable-cli --disable-opencl --extra-cflags="$CF"
  make -j"$JOBS"; make install; }
build_x265(){
  # x265 fixes the bit depth when it is compiled. The 10-bit half, for HDR, is built first and linked into the 8-bit one.
  # x265 also assembles its .S files by calling the compiler directly, without the target CMake uses.
  local common=(-DENABLE_SHARED=OFF -DENABLE_CLI=OFF -DENABLE_PIC=ON)
  [ $ARCH = aarch64 ] && common+=("-DASM_FLAGS=--target=$TRIPLE$API" -DCMAKE_SYSTEM_PROCESSOR=aarch64 -DENABLE_SVE=OFF -DENABLE_SVE2=OFF -DENABLE_SVE2_BITPERM=OFF)
  dir x265-10; "${CMAKE[@]}" "${common[@]}" -DHIGH_BIT_DEPTH=ON -DEXPORT_C_API=OFF "$SRC/x265/source"; ninja -j"$JOBS"
  dir x265; cp ../x265-10/libx265.a libx265_main10.a
  "${CMAKE[@]}" "${common[@]}" -DHIGH_BIT_DEPTH=OFF -DEXTRA_LIB=x265_main10.a -DEXTRA_LINK_FLAGS=-L. -DLINKED_10BIT=ON "$SRC/x265/source"
  ninja -j"$JOBS"; ninja install
  printf 'create libboth.a\naddlib libx265.a\naddlib libx265_main10.a\nsave\nend\n' | "$AR" -M; cp libboth.a "$PFX/lib/libx265.a"
  sed -i 's/^Libs.private:.*/Libs.private: '"$CXXLIBS"' -lm -ldl/' "$PFX/lib/pkgconfig/x265.pc"; }
build_vpx(){ dir vpx; "$SRC/vpx/configure" --prefix="$PFX" --target=$VPX --enable-pic --disable-examples --disable-tools --disable-docs \
    --disable-unit-tests --disable-vp8-encoder --disable-webm-io --disable-libyuv --enable-runtime-cpu-detect $([ $ARCH = x86_64 ] && echo --as=nasm)
  make -j"$JOBS"; make install; }
build_opus(){ dir opus; "${CMAKE[@]}" -DOPUS_BUILD_PROGRAMS=OFF -DOPUS_BUILD_TESTING=OFF "$SRC/opus"; ninja install; }
build_svt(){ dir svt; "${CMAKE[@]}" -DBUILD_APPS=OFF -DBUILD_TESTING=OFF -DSVT_AV1_LTO=OFF "$SRC/svt"; ninja -j"$JOBS" install; }
build_zimg(){ rm -rf "$WORK/zimg"; cp -r "$SRC/zimg" "$WORK/zimg"; cd "$WORK/zimg"; ./autogen.sh
  ./configure --prefix="$PFX" --host=$TRIPLE --disable-shared --enable-static --with-pic CXXFLAGS="$CF"
  make -j"$JOBS"; make install; sed -i "s/-lstdc++/$CXXLIBS/" "$PFX/lib/pkgconfig/zimg.pc"; }
# meson needs to be told what it builds for.
cross(){ cat > cross.ini <<X
[binaries]
c='$CC'
cpp='$CXX'
ar='$AR'
strip='$STRIP'
nasm='nasm'
[host_machine]
system='android'
cpu_family='$ARCH'
cpu='$ARCH'
endian='little'
X
}
# xxd turns the models into source code. Without it they are silently left out.
build_vmaf(){ command -v xxd; dir vmaf; cross
  meson setup b "$SRC/vmaf/libvmaf" --cross-file cross.ini --prefix="$PFX" --libdir=lib --buildtype=release \
    -Ddefault_library=static -Denable_tests=false -Denable_docs=false -Denable_tools=false -Dbuilt_in_models=true; ninja -C b install
  sed -i "s/^Libs:.*/& $CXXLIBS/" "$PFX/lib/pkgconfig/libvmaf.pc"; }
build_dav1d(){ dir dav1d; cross
  meson setup b "$SRC/dav1d" --cross-file cross.ini --prefix="$PFX" --libdir=lib --buildtype=release \
    -Ddefault_library=static -Denable_tools=false -Denable_tests=false; ninja -C b install; }
# configure says nothing about a misspelt part, so the lists are compared with what it switched on.
build_ffmpeg(){ dir ffmpeg; "$SRC/ffmpeg/configure" --prefix="$PFX" --target-os=android --arch=$ARCH --cpu=$CPU \
    --enable-cross-compile --cc="$CC" --cxx="$CXX" --ar="$AR" --ranlib="$RANLIB" --strip="$STRIP" --nm="$NM" \
    --pkg-config=pkg-config --pkg-config-flags=--static --extra-cflags="-ffunction-sections -fdata-sections" \
    --extra-ldflags="-Wl,--gc-sections -Wl,-z,max-page-size=16384 -static-libstdc++" --extra-libs="-lm" \
    --enable-gpl --enable-version3 --disable-doc --disable-debug --disable-ffplay --disable-ffprobe --disable-network \
    --disable-autodetect --enable-zlib --disable-indevs --enable-indev=lavfi --disable-outdevs --disable-vulkan --disable-shared --enable-static --enable-pic \
    --enable-mediacodec --enable-jni --enable-libx264 --enable-libx265 --enable-libvpx --enable-libopus --enable-libsvtav1 --enable-libdav1d --enable-libzimg --enable-libvmaf \
    --disable-encoders --enable-encoder=libx264,libx265,libvpx_vp9,libsvtav1,h264_mediacodec,hevc_mediacodec,av1_mediacodec,aac,libopus,flac,mjpeg,png,rawvideo,pcm_s16le,wrapped_avframe,movtext,srt,subrip,webvtt,ass \
    --disable-muxers --enable-muxer=mp4,mov,matroska,webm,segment,image2,image2pipe,mjpeg,hevc,null,rawvideo,wav,adts,opus \
    --disable-protocols --enable-protocol=file,pipe,fd
  local kind name
  for kind in encoder muxer; do for name in $(grep -oE -- "--enable-$kind=[a-z0-9_,]+" "$SELF" | cut -d= -f2 | tr ',' ' '); do
    grep -qi "^#define CONFIG_${name}_$kind 1" config_components.h || { echo "ffmpeg has no $kind called $name"; return 1; }; done; done
  make -j"$JOBS" ffmpeg; mkdir -p "$OUT/$ABI"; "$STRIP" -o "$OUT/$ABI/libffmpeg.so" ffmpeg; }
for s in x264 x265 vpx opus svt zimg dav1d vmaf ffmpeg; do step $s; done
ls -la "$OUT/$ABI"
