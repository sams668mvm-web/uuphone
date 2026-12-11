#!/usr/bin/env bash
# Собирает два нативных компонента для Android и кладёт их в app/src/main/jniLibs/<abi>/:
#   libtpws.so              - tpws из проекта zapret (запускается приложением как процесс)
#   libhev-socks5-tunnel.so - tun -> SOCKS5 (подключается через JNI)
#
# Нужны: Linux (или WSL), git, Android NDK. Путь к NDK: переменная ANDROID_NDK_HOME.
# Обычно этот скрипт запускает GitHub Actions (.github/workflows/build.yml).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
NDK="${ANDROID_NDK_HOME:?Задайте ANDROID_NDK_HOME (путь к Android NDK)}"
API=24
ZAPRET_REPO="${ZAPRET_REPO:-https://github.com/bol-van/zapret.git}"
HEV_REPO="${HEV_REPO:-https://github.com/heiher/hev-socks5-tunnel.git}"

BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
WORK="$ROOT/build-native"
OUT="$ROOT/app/src/main/jniLibs"

rm -rf "$WORK"
mkdir -p "$WORK" "$OUT/arm64-v8a" "$OUT/armeabi-v7a"

echo "==> Скачиваю исходники"
git clone --depth 1 "$ZAPRET_REPO" "$WORK/zapret"
git clone --depth 1 --recurse-submodules --shallow-submodules "$HEV_REPO" "$WORK/hev"

echo "==> Собираю tpws"
# tpws вызывает __android_log_print, а liblog на сборочной машине линкер не находит.
# Для нас лог не нужен, поэтому подставляем пустую заглушку.
cat > "$WORK/logstub.c" <<'EOF2'
int __android_log_print(int prio, const char *tag, const char *fmt, ...) { return 0; }
int __android_log_write(int prio, const char *tag, const char *text) { return 0; }
EOF2
build_tpws() {
  local abi="$1" cc="$2"
  "$BIN/$cc" -std=gnu99 -Os -fPIE -pie -s \
    -o "$OUT/$abi/libtpws.so" \
    "$WORK"/zapret/tpws/*.c "$WORK/logstub.c" \
    -lz
}
build_tpws arm64-v8a   "aarch64-linux-android${API}-clang"
build_tpws armeabi-v7a "armv7a-linux-androideabi${API}-clang"

echo "==> Собираю hev-socks5-tunnel"
PROJ="$WORK/ndkproj"
mkdir -p "$PROJ/jni"
ln -s "$WORK/hev" "$PROJ/jni/hev-socks5-tunnel"
cat > "$PROJ/jni/Android.mk" <<'EOF'
include $(call all-subdir-makefiles)
EOF
cat > "$PROJ/jni/Application.mk" <<EOF
APP_OPTIM := release
APP_PLATFORM := android-${API}
APP_ABI := arm64-v8a armeabi-v7a
APP_CFLAGS := -O3 -DPKGNAME=hev/htproxy
NDK_TOOLCHAIN_VERSION := clang
EOF
"$NDK/ndk-build" -C "$PROJ" -j"$(nproc)"

for abi in arm64-v8a armeabi-v7a; do
  cp "$PROJ/libs/$abi/libhev-socks5-tunnel.so" "$OUT/$abi/"
done

echo "==> Готово:"
ls -l "$OUT"/*/
