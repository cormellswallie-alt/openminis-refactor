#!/usr/bin/env bash
# Cross-compile OpenMinis Next Root Sandbox & Real Packet Capture native
# executables for Android arm64-v8a using NDK Clang, outputting as lib*.so
# into jniLibs/arm64-v8a/ so Android extracts them with 0755 permissions to
# applicationInfo.nativeLibraryDir (matching libproot.so).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC_DIR="${ROOT_DIR}/deps/root-tools"
OUT_DIR="${ROOT_DIR}/src/android/app/src/main/jniLibs/arm64-v8a"
mkdir -p "${OUT_DIR}"

NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "${NDK_HOME}" ] && [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -d "${ANDROID_SDK_ROOT}/ndk" ]; then
    NDK_HOME="$(ls -d "${ANDROID_SDK_ROOT}"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
fi
if [ -z "${NDK_HOME}" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "${ANDROID_HOME}/ndk" ]; then
    NDK_HOME="$(ls -d "${ANDROID_HOME}"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
fi

if [ -z "${NDK_HOME}" ] || [ ! -d "${NDK_HOME}" ]; then
    echo "ERROR: ANDROID_NDK_HOME not found" >&2
    exit 1
fi

HOST_TAG="$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m)"
if [ ! -d "${NDK_HOME}/toolchains/llvm/prebuilt/${HOST_TAG}" ]; then
    HOST_TAG="linux-x86_64"
fi

CC="${NDK_HOME}/toolchains/llvm/prebuilt/${HOST_TAG}/bin/aarch64-linux-android26-clang"
STRIP="${NDK_HOME}/toolchains/llvm/prebuilt/${HOST_TAG}/bin/llvm-strip"

if [ ! -x "${CC}" ]; then
    echo "ERROR: NDK compiler not found at ${CC}" >&2
    exit 1
fi

CFLAGS=(-O2 -Wall -Wextra -Werror -fPIE -pie -fstack-protector-strong)

for name in minis_root_exec minis_offload_cli minis_pcap; do
    src="${SRC_DIR}/${name}.c"
    out="${OUT_DIR}/lib${name}.so"
    echo "Building ${out} from ${src}..."
    "${CC}" "${CFLAGS[@]}" "${src}" -o "${out}"
    if [ -x "${STRIP}" ]; then
        "${STRIP}" --strip-unneeded "${out}" || true
    fi
    chmod 0755 "${out}"
done

ls -lh "${OUT_DIR}"/libminis_*.so
