#!/usr/bin/env bash
# 用 ai-input 引擎替换 librime，产出 libdeepkey_rime.so。
#
# 为什么不再走 CMake：原来那套要拉 librime + boost + yaml-cpp + leveldb，
# 编十几分钟。现在 native 侧只剩「JNI 壳 + 适配层」两个 .cc，直接一条
# clang++ 命令就够，也不再需要 RIME_SRC / BOOST_SRC。
#
# 两个角色分清：
#   native/rime/rime_jni.cc   JNI 面（不动）
#   native/rime/ai_bridge.cc  用 ai_ime.h 实现 rime_bridge.h（我们写的）
#   native/ai/prebuilt/.../libaiime.so  Zig 交叉编译的引擎（带 SOURCE.txt 记来源）
#
# 用法：
#   ANDROID_NDK_HOME=/path/to/ndk bash tools/ai/build-android.sh
#
# 产物：app/src/main/jniLibs/arm64-v8a/libdeepkey_rime.so
#
# 注意：native/rime/rime_bridge.cc（librime 版实现）保留在树里作对照，
# 本脚本**不编译**它——两者定义同一批符号，同时编会重复定义。

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME 必须指向一个已安装的 NDK}"

# arm64 从 API 21 起；我们的引擎目标也是 21+（4.4/4.9 老机是 32 位的事，
# 另开 armv7 目标时再补 arm-linux-androideabi 那条命令）。
API=${API:-21}
HOST_TAG=linux-x86_64
[ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-x86_64" ] && HOST_TAG=darwin-x86_64
CXX="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin/aarch64-linux-android${API}-clang++"
READELF="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG/bin/llvm-readelf"
[ -x "$CXX" ] || { echo "找不到编译器：$CXX" >&2; exit 1; }

PREBUILT="$ROOT/native/ai/prebuilt/arm64-v8a"
OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$OUT"

[ -f "$PREBUILT/libaiime.so" ] || { echo "缺少 $PREBUILT/libaiime.so" >&2; exit 1; }

echo "== 编译 libdeepkey_rime.so（API $API）=="
"$CXX" -shared -fPIC -O2 -std=c++17 \
  -fvisibility=hidden -static-libstdc++ \
  "$ROOT/native/rime/rime_jni.cc" \
  "$ROOT/native/rime/ai_bridge.cc" \
  -I"$ROOT/native/rime" \
  -I"$ROOT/native/ai/include" \
  -L"$PREBUILT" -laiime \
  -Wl,--version-script="$ROOT/native/rime/jni.map" \
  -Wl,-soname,libdeepkey_rime.so \
  -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
  -Wl,--no-undefined \
  -o "$OUT/libdeepkey_rime.so"

# 把引擎一起放进 jniLibs：运行时 dlopen 找的是同一目录。
cp -f "$PREBUILT/libaiime.so" "$OUT/libaiime.so"

echo "== 自证：检查依赖与导出 =="
if [ -x "$READELF" ]; then
  NEEDED=$("$READELF" -d "$OUT/libdeepkey_rime.so" | awk '/NEEDED/{print $NF}' | tr -d '[]' | paste -sd, -)
  echo "DT_NEEDED: $NEEDED"
  case "$NEEDED" in
    *libaiime.so*) ;;
    *) echo "错误：没有链到 libaiime.so" >&2; exit 1 ;;
  esac
  case "$NEEDED" in
    *librime*) echo "错误：仍然链着 librime" >&2; exit 1 ;;
  esac
  # 只该导出 Java_* 与 JNI_OnLoad；bridge 的 C++ 符号必须被 version script 藏起来。
  # 注意：awk 里过滤，不要用 grep -v —— 一条都没匹配上时 grep 返回 1，
  # 在 set -e 下会把整个脚本中断（第一次 CI 就栽在这）。
  EXPORTED=$("$READELF" --dyn-syms "$OUT/libdeepkey_rime.so" \
    | awk '$7!="UND" && $5=="GLOBAL" && $8!~/^Java_/ && $8!="JNI_OnLoad"{printf "%s ", $8}')
  echo "额外导出（应为空或仅弱符号）: ${EXPORTED:-<无>}"
  # libc++ 必须静态链进来：apk 的 jniLibs 里没有 libc++_shared.so。
  case "$NEEDED" in
    *libc++_shared*) echo "错误：libc++ 是动态链接，apk 里没有这个库" >&2; exit 1 ;;
  esac
  # 16 KB 页对齐（Android 15+ 部分设备要求）。
  # 16 KB 页对齐：Android 15+ 部分设备与 Play 上传都要求，r27 之前默认为 4 KB。
  ALIGN=$("$READELF" -l "$OUT/libdeepkey_rime.so" | awk '/LOAD/{print $NF}' | sort -u | tr '\n' ' ')
  echo "LOAD 对齐: $ALIGN"
  case "$ALIGN" in
    *0x4000*) ;;
    *) echo "警告：LOAD 对齐不是 16 KB（$ALIGN）" >&2 ;;
  esac
fi
ls -l "$OUT"
echo "== 完成 =="
