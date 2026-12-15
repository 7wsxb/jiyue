#!/usr/bin/env bash
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
src=("$here/jiyue_tts.c" "$here"/sg_*.c "$here"/x40_*.c "$here"/tx_*.c)
out=${1:?Specify a build directory containing generated/}
flags=(-std=c11 -O3 -ffunction-sections -fdata-sections -Wall -Wextra -fPIC -fvisibility=hidden -I"$out/generated")
soname=libjiyue_tts.so

case "$(uname -s)" in
    Darwin) tag=darwin-x86_64; host=libjiyue_tts.dylib; link=(-dynamiclib -Wl,-install_name,@rpath/$host) ;;
    Linux)  tag=linux-x86_64;  host=$soname; link=(-shared -Wl,-soname,$host) ;;
    *) echo "Unsupported build host" >&2; exit 1 ;;
esac
jdk=${JAVA_HOME:-}
if [[ -z "$jdk" ]]; then
    if [[ $tag == darwin-* ]]; then jdk=$(/usr/libexec/java_home)
    else jdk=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")"); fi
fi
jni=(-I"$jdk/include" -I"$jdk/include/${tag%%-*}")
mkdir -p "$out/host"
"${CC:-cc}" "${flags[@]}" "${link[@]}" "${jni[@]}" "${src[@]}" -lm -o "$out/host/$host"

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [[ -z "$sdk" && -f "$root/local.properties" ]]; then
    sdk=$(sed -n 's/^sdk\.dir=//p' "$root/local.properties")
fi
ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
if [[ -z "$ndk" && -n "$sdk" ]]; then
    for dir in "$sdk"/ndk/*; do
        if [[ -x "$dir/toolchains/llvm/prebuilt/$tag/bin/clang" ]]; then ndk=$dir; fi
    done
fi
if [[ -n "$ndk" ]]; then
    bin="$ndk/toolchains/llvm/prebuilt/$tag/bin"
    echo "Android NDK: $ndk"
else
    # SDK build-tools ship Android libc/libm link stubs for RenderScript.
    # Only use them for this C-only build when no NDK is installed.
    stubs=
    for dir in "$sdk"/build-tools/*/renderscript/lib/intermediates; do
        if [[ -d "$dir" ]]; then stubs=$dir; fi
    done
    if [[ -z "$stubs" ]]; then echo "Set ANDROID_NDK_HOME." >&2; exit 1; fi
    # The JDK header includes stdio but uses no stdio types in C.
    sed '/^#include <stdio.h>/d' "$jdk/include/jni.h" > "$out/host/jni.h"
    lld=$(command -v ld.lld || true)
    if [[ -z "$lld" && -n "$sdk" ]]; then
        for path in "$sdk"/build-tools/*/lld; do
            if [[ -x "$path" ]]; then lld=$path; fi
        done
    fi
    if [[ -z "$lld" ]]; then
        echo "Set ANDROID_NDK_HOME or provide clang and ld.lld." >&2
        exit 1
    fi
    echo "Freestanding Android build with clang and $lld"
fi

build_android() {
    local abi=$1 target=${2}26
    local dest="$out/android/$abi"
    local obj="$out/obj/$abi"
    mkdir -p "$dest" "$obj"
    if [[ -n "$ndk" ]]; then
        "$bin/$target-clang" "${flags[@]}" -shared "${src[@]}" -lm \
            -Wl,--no-undefined,--gc-sections,-z,max-page-size=16384,-soname,$soname -o "$dest/$soname"
    else
        local objects=() file
        for file in "${src[@]}"; do
            clang --target="$target" "${flags[@]}" -I"$out/host" -I"$jdk/include/${tag%%-*}" \
                -ffreestanding -fno-stack-protector -c "$file" -o "$obj/${file##*/}.o"
            objects+=("$obj/${file##*/}.o")
        done
        "$lld" -flavor gnu -shared --no-undefined --gc-sections -z max-page-size=16384 \
            -soname "$soname" "${objects[@]}" -L"$stubs/$abi" -lc -lm -lcompiler_rt -o "$dest/$soname"
    fi
}

build_android arm64-v8a aarch64-linux-android
build_android armeabi-v7a armv7a-linux-androideabi
build_android x86 i686-linux-android
build_android x86_64 x86_64-linux-android
echo "Libraries written to $out"
