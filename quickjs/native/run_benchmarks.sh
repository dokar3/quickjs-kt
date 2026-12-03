#!/usr/bin/env bash
set -euo pipefail

NATIVE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${NATIVE_DIR}/../.." && pwd)"
BENCH_DIR="${NATIVE_DIR}/bench"
JNI_DIR="${NATIVE_DIR}/jni"
OUT_DIR="${NATIVE_DIR}/build/bench"
mkdir -p "${OUT_DIR}"

UNAME_S="$(uname -s)"
UNAME_M="$(uname -m)"
EXE_SUFFIX=""
case "${UNAME_S}" in
    Darwin*)
        JNI_OS="darwin"
        case "${UNAME_M}" in
            arm64|aarch64) PROP_KEY="JAVA_HOME_MACOS_AARCH64" ;;
            *)             PROP_KEY="JAVA_HOME_MACOS_X64" ;;
        esac
        ;;
    Linux*)
        JNI_OS="linux"
        case "${UNAME_M}" in
            arm64|aarch64) PROP_KEY="JAVA_HOME_LINUX_AARCH64" ;;
            *)             PROP_KEY="JAVA_HOME_LINUX_X64" ;;
        esac
        ;;
    MINGW*|MSYS*|CYGWIN*)
        JNI_OS="win32"
        EXE_SUFFIX=".exe"
        PROP_KEY="JAVA_HOME_WINDOWS_X64"
        ;;
    *)
        echo "Unsupported OS: ${UNAME_S}" >&2
        exit 1
        ;;
esac

read_prop() {
    local key="$1"
    if [[ ! -f "${REPO_ROOT}/local.properties" ]]; then
        return 0
    fi
    local val
    val="$(grep -E "^[[:space:]]*${key}[[:space:]]*=" "${REPO_ROOT}/local.properties" | head -n 1 | cut -d= -f2- | tr -d '\r' | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' || true)"
    val="${val//\\:/:}"
    val="${val//\\\\/\\}"
    printf '%s' "${val}"
}

# Locate JDK home (platform-specific env -> JAVA_HOME -> local.properties -> system)
JDK=""
JDK_CANDIDATES=(
    "${!PROP_KEY:-}"
    "${JAVA_HOME:-}"
    "$(read_prop "${PROP_KEY}")"
    "$(read_prop "JAVA_HOME")"
)
if [[ "${JNI_OS}" == "darwin" && -x /usr/libexec/java_home ]]; then
    JDK_CANDIDATES+=("$(/usr/libexec/java_home 2>/dev/null || true)")
fi
if command -v javac >/dev/null 2>&1; then
    javac_bin="$(readlink -f "$(command -v javac)" 2>/dev/null || command -v javac)"
    JDK_CANDIDATES+=("$(cd "$(dirname "${javac_bin}")/.." && pwd)")
fi
for cand in "${JDK_CANDIDATES[@]}"; do
    if [[ -n "${cand}" && -f "${cand}/include/jni.h" ]]; then
        JDK="${cand}"
        break
    fi
done
if [[ -z "${JDK}" ]]; then
    echo "Cannot locate JDK (need include/jni.h). Set JAVA_HOME." >&2
    exit 1
fi

if command -v zig >/dev/null 2>&1; then
    if [[ "${JNI_OS}" == "win32" ]]; then
        CC_CMD=(zig cc -target x86_64-windows-gnu -fno-sanitize=undefined)
    else
        CC_CMD=(zig cc -fno-sanitize=undefined)
    fi
elif command -v clang >/dev/null 2>&1; then
    CC_CMD=(clang)
elif command -v gcc >/dev/null 2>&1; then
    CC_CMD=(gcc)
else
    CC_CMD=(cc)
fi

OUT_BIN="${OUT_DIR}/jni_bench_runner${EXE_SUFFIX}"
LINK_FLAGS=()
if [[ "${JNI_OS}" == "win32" ]]; then
    LINK_FLAGS=("-L${JDK}/lib" -ljvm)
else
    JVM_LIB_DIR="${JDK}/lib/server"
    LINK_FLAGS=("-L${JVM_LIB_DIR}" "-Wl,-rpath,${JVM_LIB_DIR}" -ljvm)
fi

"${CC_CMD[@]}" \
    -std=gnu99 -Os -DNDEBUG -Wall -Wextra \
    "-I${JNI_DIR}" \
    "-I${BENCH_DIR}" \
    "-I${JDK}/include" \
    "-I${JDK}/include/${JNI_OS}" \
    "${BENCH_DIR}"/*.c \
    "${JNI_DIR}/jni_string_util.c" \
    "${LINK_FLAGS[@]}" \
    -o "${OUT_BIN}"

if [[ "${JNI_OS}" == "win32" ]]; then
    JDK_POSIX="$(cygpath -u "${JDK}" 2>/dev/null || printf '%s' "${JDK}")"
    export PATH="${JDK_POSIX}/bin/server:${JDK_POSIX}/bin:${PATH}"
fi
exec "${OUT_BIN}"
