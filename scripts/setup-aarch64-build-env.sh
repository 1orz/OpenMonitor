#!/usr/bin/env bash
# ==============================================================================
# setup-aarch64-build-env.sh
#
# Sets up a complete Android build environment on Linux aarch64 (Termux proot).
# Google only ships x86_64 Linux SDK tools, so this script replaces them with
# community-built aarch64 alternatives. The project source code stays clean —
# all platform-specific workarounds live here.
#
# Prerequisites: Termux proot-distro (Ubuntu) with packages:
#   pkg install clang lld ndk-sysroot binutils-is-llvm
#
# Usage:
#   bash scripts/setup-aarch64-build-env.sh
# ==============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
TOOLS_DIR="$HOME/tools"
SDK_DIR="$HOME/android-sdk"
TERMUX_BIN="/data/data/com.termux/files/usr/bin"
TERMUX_APT="$TERMUX_BIN/apt -o Dir::Etc=$TERMUX_BIN/../etc/apt -o Dir::State=$TERMUX_BIN/../var/lib/apt -o Dir::Cache=$TERMUX_BIN/../var/cache/apt"

msg()  { printf "\n\033[1;32m==> %s\033[0m\n" "$1"; }
err()  { printf "\033[1;31mERROR: %s\033[0m\n" "$1" >&2; exit 1; }

[ "$(uname -m)" = "aarch64" ] || err "This script is for aarch64 only"
command -v curl  >/dev/null || err "curl required"
command -v unzip >/dev/null || err "unzip required"
[ -x "$TERMUX_BIN/clang" ] || err "Termux clang required (pkg install clang)"
[ -x "$TERMUX_BIN/lld" ]   || err "Termux lld required (pkg install lld)"

mkdir -p "$TOOLS_DIR" "$SDK_DIR"

# ── 1. JDK 17 ───────────────────────────────────────────────────────────────
if [ ! -d "$TOOLS_DIR/jdk-17.0.2" ]; then
  msg "Installing JDK 17"
  curl -fSL -o /tmp/jdk17.tar.gz \
    "https://download.java.net/java/GA/jdk17.0.2/dfd4a8d0985749f896bed50d7138ee7f/8/GPL/openjdk-17.0.2_linux-aarch64_bin.tar.gz"
  tar xzf /tmp/jdk17.tar.gz -C "$TOOLS_DIR" && rm /tmp/jdk17.tar.gz
fi
export JAVA_HOME="$TOOLS_DIR/jdk-17.0.2"
export PATH="$JAVA_HOME/bin:$PATH"
msg "JDK: $(java -version 2>&1 | head -1)"

# ── 2. Go ────────────────────────────────────────────────────────────────────
if [ ! -d "$TOOLS_DIR/go" ]; then
  msg "Installing Go"
  curl -fSL -o /tmp/go.tar.gz "https://go.dev/dl/go1.23.4.linux-arm64.tar.gz"
  tar xzf /tmp/go.tar.gz -C "$TOOLS_DIR" && rm /tmp/go.tar.gz
fi
export PATH="$TOOLS_DIR/go/bin:$PATH"
msg "Go: $(go version)"

# ── 3. Android SDK ──────────────────────────────────────────────────────────
if [ ! -d "$SDK_DIR/cmdline-tools/latest" ]; then
  msg "Installing Android cmdline-tools"
  curl -fSL -o /tmp/cmdline-tools.zip \
    "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
  mkdir -p /tmp/cmdline-tmp
  unzip -q /tmp/cmdline-tools.zip -d /tmp/cmdline-tmp
  mkdir -p "$SDK_DIR/cmdline-tools"
  mv /tmp/cmdline-tmp/cmdline-tools "$SDK_DIR/cmdline-tools/latest"
  rm -rf /tmp/cmdline-tools.zip /tmp/cmdline-tmp
fi
export ANDROID_HOME="$SDK_DIR"
export PATH="$SDK_DIR/cmdline-tools/latest/bin:$PATH"

yes | sdkmanager --licenses >/dev/null 2>&1 || true
msg "Installing SDK components"
# compileSdk is 37 (androidx.core 1.19.0+ requires it). build-tools stays at
# 36.0.0 — its version is decoupled from compileSdk, and the aarch64 aapt2
# override below is built for 36.0.0. Only the platform jar needs to be 37.
sdkmanager "platforms;android-37" "build-tools;36.0.0" "platform-tools" \
           "ndk;28.2.13676358" 2>&1 | grep -E "Installing|done" || true

# ── 4. Replace x86_64 build-tools with aarch64 binaries ─────────────────────
msg "Replacing build-tools with aarch64 native binaries"
TOOLS_URL="https://github.com/1orz/android-sdk-tools/releases/download/35.0.2-aarch64/android-sdk-tools-aarch64.zip"
if ! file "$SDK_DIR/build-tools/36.0.0/aapt2" 2>/dev/null | grep -q "aarch64"; then
  curl -fSL -o /tmp/sdk-tools-aarch64.zip "$TOOLS_URL"
  TMP_EXTRACT=/tmp/sdk-tools-aarch64
  mkdir -p "$TMP_EXTRACT"
  unzip -o /tmp/sdk-tools-aarch64.zip -d "$TMP_EXTRACT"
  for bin in aapt aapt2 aidl zipalign dexdump split-select; do
    [ -f "$TMP_EXTRACT/$bin" ] && cp "$TMP_EXTRACT/$bin" "$SDK_DIR/build-tools/36.0.0/$bin"
  done
  chmod +x "$SDK_DIR/build-tools/36.0.0/"*
  rm -rf /tmp/sdk-tools-aarch64.zip "$TMP_EXTRACT"
fi

# ── 5. Native CMake + ninja ─────────────────────────────────────────────────
CMAKE_VER="3.31.6"
if [ ! -f "$TOOLS_DIR/cmake-${CMAKE_VER}-linux-aarch64/bin/cmake" ]; then
  msg "Installing CMake $CMAKE_VER"
  curl -fSL -o /tmp/cmake.tar.gz \
    "https://github.com/Kitware/CMake/releases/download/v${CMAKE_VER}/cmake-${CMAKE_VER}-linux-aarch64.tar.gz"
  tar xzf /tmp/cmake.tar.gz -C "$TOOLS_DIR" && rm /tmp/cmake.tar.gz
fi

SDK_CMAKE="$SDK_DIR/cmake/3.22.1"
mkdir -p "$SDK_CMAKE/bin"
cp "$TOOLS_DIR/cmake-${CMAKE_VER}-linux-aarch64/bin/cmake" "$SDK_CMAKE/bin/"
cp "$TOOLS_DIR/cmake-${CMAKE_VER}-linux-aarch64/bin/ctest" "$SDK_CMAKE/bin/"
cp "$TOOLS_DIR/cmake-${CMAKE_VER}-linux-aarch64/bin/cpack" "$SDK_CMAKE/bin/"
rm -rf "$SDK_CMAKE/share"
cp -r "$TOOLS_DIR/cmake-${CMAKE_VER}-linux-aarch64/share" "$SDK_CMAKE/share"

# Ninja
msg "Installing ninja"
NINJA_DIR="$TOOLS_DIR/ninja-aarch64"
if [ ! -f "$NINJA_DIR/bin/ninja" ]; then
  mkdir -p "$NINJA_DIR"
  (cd /tmp && $TERMUX_APT download ninja libandroid-spawn 2>/dev/null || true)
  for deb in /tmp/ninja_*.deb /tmp/libandroid-spawn_*.deb; do
    [ -f "$deb" ] && dpkg-deb -x "$deb" "$NINJA_DIR"
  done
fi
NINJA_BIN="$NINJA_DIR/data/data/com.termux/files/usr/bin/ninja"
NINJA_LIB="$NINJA_DIR/data/data/com.termux/files/usr/lib"
cat > "$SDK_CMAKE/bin/ninja" << WRAPPER
#!/bin/sh
export LD_LIBRARY_PATH=$NINJA_LIB:\$LD_LIBRARY_PATH
exec $NINJA_BIN "\$@"
WRAPPER
chmod +x "$SDK_CMAKE/bin/ninja"

# ── 6. NDK clang/lld wrappers ───────────────────────────────────────────────
setup_ndk_wrappers() {
  local NDK_DIR="$1"
  local NDK_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
  [ -d "$NDK_BIN" ] || return

  local CLANG_VER
  CLANG_VER=$(ls "$NDK_BIN"/clang-[0-9]* 2>/dev/null | head -1 | grep -oP 'clang-\K[0-9]+')
  [ -z "$CLANG_VER" ] && return

  local RESDIR="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/lib/clang/$CLANG_VER"
  msg "Patching NDK $(basename "$NDK_DIR") (clang-$CLANG_VER)"

  # Backup original x86_64 clang
  [ -f "$NDK_BIN/clang-${CLANG_VER}.x86_64.bak" ] || \
    mv "$NDK_BIN/clang-$CLANG_VER" "$NDK_BIN/clang-${CLANG_VER}.x86_64.bak" 2>/dev/null || true

  # IMPORTANT: remove symlinks first (clang++ → clang → clang-N),
  # otherwise writing to clang++ follows the chain and overwrites clang-N
  rm -f "$NDK_BIN/clang" "$NDK_BIN/clang++" "$NDK_BIN/clang-$CLANG_VER"

  # C compiler
  for f in "clang-$CLANG_VER" "clang"; do
    cat > "$NDK_BIN/$f" << WRAPPER
#!/bin/sh
exec $TERMUX_BIN/clang -resource-dir=$RESDIR "\$@"
WRAPPER
    chmod +x "$NDK_BIN/$f"
  done

  # C++ compiler — three pieces:
  #   1. Translate -static-libstdc++ (NDK-specific flag that vanilla clang
  #      misinterprets as -Bstatic -lc++_shared which doesn't exist).
  #   2. Detect compile-only vs link (the link-only flags below break -c/-S/-E
  #      since there's nothing to link).
  #   3. On link, supply NDK runtime bits Termux clang doesn't ship: libunwind
  #      and libclang_rt.builtins-<arch>-android.a. Without these the C++ JNI
  #      modules (cpuinfo-bridge, vulkan-info) fail to link.
  cat > "$NDK_BIN/clang++" << 'OUTER'
#!/bin/sh
args=""
linking=true
for arg in "$@"; do
  case "$arg" in
    -c|-S|-E|-M|-MM) linking=false ;;
  esac
  case "$arg" in
    -static-libstdc++) args="$args -nostdlib++ -lc++_static -lc++abi" ;;
    *) args="$args $arg" ;;
  esac
done
if $linking; then
  case "$args" in
    *armv7*|*arm-*)
      RT_SUFFIX="arm-android"
      UNWIND_DIR="RESDIR_PLACEHOLDER/lib/linux/arm"
      ;;
    *)
      RT_SUFFIX="aarch64-android"
      UNWIND_DIR="RESDIR_PLACEHOLDER/lib/linux/aarch64"
      ;;
  esac
  exec CLANGXX_PLACEHOLDER -resource-dir=RESDIR_PLACEHOLDER $args \
    -L"$UNWIND_DIR" -lunwind \
    "RESDIR_PLACEHOLDER/lib/linux/libclang_rt.builtins-${RT_SUFFIX}.a"
else
  exec CLANGXX_PLACEHOLDER -resource-dir=RESDIR_PLACEHOLDER $args
fi
OUTER
  sed -i "s|RESDIR_PLACEHOLDER|$RESDIR|g;s|CLANGXX_PLACEHOLDER|$TERMUX_BIN/clang++|g" "$NDK_BIN/clang++"
  chmod +x "$NDK_BIN/clang++"

  # lld and llvm-* tools
  for tool in lld llvm-ar llvm-strip llvm-objcopy llvm-nm llvm-readelf llvm-objdump llvm-ranlib; do
    [ -f "$NDK_BIN/$tool" ] || continue
    file "$NDK_BIN/$tool" 2>/dev/null | grep -qE "x86-64|symbolic link" || continue
    rm -f "$NDK_BIN/$tool"
    cat > "$NDK_BIN/$tool" << WRAPPER
#!/bin/sh
exec $TERMUX_BIN/$tool "\$@"
WRAPPER
    chmod +x "$NDK_BIN/$tool"
  done
}

for ndk_dir in "$SDK_DIR"/ndk/*/; do
  [ -d "$ndk_dir" ] && setup_ndk_wrappers "$ndk_dir"
done

# ── 7. Rust toolchain (rustup + aarch64-linux-android target + cargo-ndk) ───
# Required by the :daemon-rust Gradle module which exec's `cargo ndk` at build
# time. Installed under $HOME/.cargo so it doesn't depend on system rust.
export PATH="$HOME/.cargo/bin:$PATH"
if [ ! -x "$HOME/.cargo/bin/rustc" ]; then
  msg "Installing Rust (rustup, minimal profile)"
  curl --proto '=https' --tlsv1.2 -fsSL https://sh.rustup.rs -o /tmp/rustup-init.sh
  sh /tmp/rustup-init.sh -y --default-toolchain stable --profile minimal --no-modify-path
  rm -f /tmp/rustup-init.sh
fi
msg "Rust: $(rustc --version)"

if ! rustup target list --installed 2>/dev/null | grep -q aarch64-linux-android; then
  msg "Adding rustup target aarch64-linux-android"
  rustup target add aarch64-linux-android
fi

if [ ! -x "$HOME/.cargo/bin/cargo-ndk" ]; then
  msg "Installing cargo-ndk"
  cargo install cargo-ndk
fi

# ── 8. Android debug keystore ───────────────────────────────────────────────
# Required by :daemon-rust:computeCertSha256Debug, which reads the certificate
# from ~/.android/debug.keystore to embed its SHA-256 into the Rust binary.
# AGP normally auto-creates this on first build, but only on hosts where the
# Studio/AGP-bundled keytool path is wired up; on a bare aarch64 Linux it
# isn't, so generate it ourselves with the conventional debug values.
DEBUG_KEYSTORE="$HOME/.android/debug.keystore"
if [ ! -f "$DEBUG_KEYSTORE" ]; then
  msg "Generating Android debug keystore at $DEBUG_KEYSTORE"
  mkdir -p "$HOME/.android"
  "$JAVA_HOME/bin/keytool" -genkey -v -keystore "$DEBUG_KEYSTORE" \
    -storepass android -alias androiddebugkey -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

# ── 9. local.properties + user gradle.properties ────────────────────────────
# Update sdk.dir in-place rather than truncating — local.properties may carry
# project-specific keys (daemon.handshake.key) that must be preserved.
msg "Setting sdk.dir in local.properties"
LOCAL_PROPS="$PROJECT_DIR/local.properties"
touch "$LOCAL_PROPS"
if grep -q '^sdk.dir=' "$LOCAL_PROPS"; then
  # Use | as sed delimiter so SDK_DIR's slashes don't escape
  sed -i "s|^sdk.dir=.*|sdk.dir=$SDK_DIR|" "$LOCAL_PROPS"
else
  printf 'sdk.dir=%s\n' "$SDK_DIR" >> "$LOCAL_PROPS"
fi

# User-level gradle.properties — keep host-specific knobs out of the project.
GRADLE_USER_PROPS="$HOME/.gradle/gradle.properties"
mkdir -p "$HOME/.gradle"
touch "$GRADLE_USER_PROPS"

if ! grep -q "aapt2FromMavenOverride" "$GRADLE_USER_PROPS"; then
  # aapt2 is fetched from Maven as an x86_64 binary; override with the
  # aarch64 native one so AGP doesn't try to exec the wrong arch.
  echo "android.aapt2FromMavenOverride=$SDK_DIR/build-tools/36.0.0/aapt2" >> "$GRADLE_USER_PROPS"
  msg "Added aapt2 override to $GRADLE_USER_PROPS"
fi

if ! grep -q "^org.gradle.jvmargs=" "$GRADLE_USER_PROPS"; then
  # Project default (-Xmx2048m) OOMs D8 when merging the dex. Bump heap and
  # cap workers so multi-module Kotlin compilation doesn't fan out past what
  # a 16 GB Termux proot can hold alongside swap.
  echo "org.gradle.jvmargs=-Xmx6g -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8" >> "$GRADLE_USER_PROPS"
  echo "org.gradle.workers.max=3" >> "$GRADLE_USER_PROPS"
  msg "Added JVM heap + worker limit to $GRADLE_USER_PROPS"
fi

# ── Done ─────────────────────────────────────────────────────────────────────
msg "Setup complete!"
cat << 'BANNER'

Add to your shell profile (~/.bashrc or ~/.zshrc):

  export JAVA_HOME=$HOME/tools/jdk-17.0.2
  export ANDROID_HOME=$HOME/android-sdk
  export PATH=$JAVA_HOME/bin:$HOME/.cargo/bin:$HOME/tools/go/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH

Then build:

  ./gradlew assembleDebug --no-daemon

BANNER
