#!/usr/bin/env bash
set -euo pipefail

# Reproducible ARM64 Android QEMU engine build based on Limbo's documented
# QEMU 5.1.0 / NDK r22b recipe. This builds the engine only; it does not
# claim the PocketPC Java UI is wired to the Limbo JNI frontend yet.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK_DIR="${POCKETPC_NATIVE_WORKDIR:-$ROOT_DIR/.native-build}"
LIMBO_TAG="v6.0.1-LimboEmulator"
QEMU_TAG="v5.1.0"
GLIB_TAG="2.56.1"
LIBFFI_TAG="v3.3"
PIXMAN_TAG="pixman-0.40.0"
SDL_TAG="release-2.0.8"

: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must point to Android NDK r22b}"
export NDK_ROOT="$ANDROID_NDK_HOME"
export PATH="$ANDROID_NDK_HOME:$PATH"

mkdir -p "$WORK_DIR"
cd "$WORK_DIR"

clone_tag() {
  local url="$1" tag="$2" dest="$3"
  if [[ ! -d "$dest/.git" ]]; then
    git clone --depth 1 --branch "$tag" "$url" "$dest"
  else
    git -C "$dest" fetch --depth 1 origin "refs/tags/$tag:refs/tags/$tag"
    git -C "$dest" checkout --detach "$tag"
  fi
}

clone_tag https://github.com/limboemu/limbo.git "$LIMBO_TAG" limbo
clone_tag https://github.com/qemu/qemu.git "$QEMU_TAG" qemu-src
clone_tag https://github.com/GNOME/glib.git "$GLIB_TAG" glib-src
clone_tag https://github.com/libffi/libffi.git "$LIBFFI_TAG" libffi-src
clone_tag https://github.com/aseprite/pixman.git "$PIXMAN_TAG" pixman-src
clone_tag https://github.com/libsdl-org/SDL.git "$SDL_TAG" sdl-src

JNI="$WORK_DIR/limbo/limbo-android-lib/src/main/jni"
mkdir -p "$JNI/qemu" "$JNI/glib" "$JNI/libffi" "$JNI/pixman" "$JNI/SDL2"
cp -a qemu-src/. "$JNI/qemu/"
cp -a glib-src/. "$JNI/glib/"
cp -a libffi-src/. "$JNI/libffi/"
cp -a pixman-src/. "$JNI/pixman/"
cp -a sdl-src/. "$JNI/SDL2/"

# Git checkouts of libffi and Pixman do not include generated configure scripts.
# Generate them before Limbo invokes the dependency build.
(cd "$JNI/libffi" && ./autogen.sh)
(cd "$JNI/pixman" && ./autogen.sh)

patch -d "$JNI/qemu" -p1 < "$JNI/patches/qemu-5.1.0.patch"
patch -d "$JNI/glib" -p1 < "$JNI/patches/glib-2.56.1.patch"
patch -d "$JNI/SDL2" -p1 < "$JNI/patches/sdl2-2.0.8.patch"

# Build both supported ARM Android userspace ABIs. Each ABI gets its own
# complete set of QEMU and support libraries; no existing guest features are removed.
for HOST_ABI in arm64-v8a armeabi-v7a; do
  echo "===== Building QEMU for Android host ABI: $HOST_ABI ====="
  make -C "$JNI" clean || true
  make -C "$JNI" limbo \
    BUILD_HOST="$HOST_ABI" \
    BUILD_GUEST=x86_64-softmmu \
    NDK_ROOT="$ANDROID_NDK_HOME" \
    USE_KVM=false \
    USE_SDL=true \
    USE_SDL_AUDIO=true \
    USE_AAUDIO=true \
    BUILD_THREADS="${BUILD_THREADS:-2}"

  OUT="$ROOT_DIR/native-engine-artifacts/$HOST_ABI"
  mkdir -p "$OUT/jniLibs/$HOST_ABI" "$OUT/assets/roms"
  # Limbo splits common support libraries and the guest QEMU library across
  # modules. Both sets are required at runtime.
  SRC_COMMON_LIBS="$WORK_DIR/limbo/limbo-android-lib/src/main/jniLibs/$HOST_ABI"
  SRC_GUEST_LIBS="$WORK_DIR/limbo/limbo-android-x86/src/main/jniLibs/$HOST_ABI"
  SRC_ASSETS="$WORK_DIR/limbo/limbo-android-x86/src/main/assets"

  for src in "$SRC_COMMON_LIBS" "$SRC_GUEST_LIBS"; do
    if [[ ! -d "$src" ]]; then
      echo "Expected Limbo native library directory was not produced for $HOST_ABI: $src" >&2
      exit 1
    fi
  done

  cp -aLv "$SRC_COMMON_LIBS/." "$OUT/jniLibs/$HOST_ABI/"
  cp -aLv "$SRC_GUEST_LIBS/." "$OUT/jniLibs/$HOST_ABI/"

  for dependency in libcompat-limbo.so libglib-2.0.so libcompat-musl.so libpixman-1.so libSDL2.so; do
    if [[ ! -f "$OUT/jniLibs/$HOST_ABI/$dependency" ]]; then
      echo "Required QEMU runtime dependency is missing for $HOST_ABI: $dependency" >&2
      exit 1
    fi
  done
  if [[ ! -f "$OUT/jniLibs/$HOST_ABI/libqemu-system-x86_64.so" ]]; then
    echo "Guest QEMU shared library is missing for $HOST_ABI" >&2
    exit 1
  fi

  # GitHub Actions artifact upload must contain real files, not symlinks.
  if find "$OUT/jniLibs/$HOST_ABI" -type l -print -quit | grep -q .; then
    echo "Native library output for $HOST_ABI still contains symlinks." >&2
    exit 1
  fi

  if [[ -d "$SRC_ASSETS/roms" ]]; then
    cp -a "$SRC_ASSETS/roms/." "$OUT/assets/roms/"
  fi
  cp "$WORK_DIR/limbo/COPYING" "$OUT/COPYING.Limbo-GPL-2.0"
  printf '%s\\n' \
    "Limbo tag: $LIMBO_TAG" \
    "QEMU tag: $QEMU_TAG" \
    "GLib tag: $GLIB_TAG" \
    "libffi tag: $LIBFFI_TAG" \
    "Pixman tag: $PIXMAN_TAG" \
    "SDL tag: $SDL_TAG" \
    "Host ABI: $HOST_ABI" \
    "Guest target: x86_64-softmmu" \
    "KVM: disabled (TCG build)" \
    > "$OUT/BUILD-METADATA.txt"
  echo "Native engine build outputs: $OUT"
done
