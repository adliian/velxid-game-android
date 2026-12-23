#!/usr/bin/env bash
set -euo pipefail

# Cross-compiles static OpenSSL 3.x + static FreeRDP 3.x (with AMediaCodec H.264/AVC420)
# for Android NDK 27 targeting arm64-v8a and armeabi-v7a.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

OPENSSL_VERSION="${OPENSSL_VERSION:-3.4.0}"
FREERDP_TAG="${FREERDP_TAG:-3.10.3}"
ANDROID_API="${ANDROID_API:-26}"
ABIS="${ABIS:-arm64-v8a armeabi-v7a}"
PREBUILT_DIR="${FREERDP_PREBUILT_DIR:-${ROOT_DIR}/prebuilt}"
WORK_DIR="${WORK_DIR:-${ROOT_DIR}/.native-build-work}"
JOBS="${JOBS:-$(nproc 2>/dev/null || echo 4)}"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    if [[ -n "${ANDROID_NDK_ROOT:-}" ]]; then
        ANDROID_NDK_HOME="${ANDROID_NDK_ROOT}"
    elif [[ -n "${ANDROID_HOME:-}" && -d "${ANDROID_HOME}/ndk/27.2.12479018" ]]; then
        ANDROID_NDK_HOME="${ANDROID_HOME}/ndk/27.2.12479018"
    else
        echo "ERROR: Set ANDROID_NDK_HOME (NDK 27) before running this script." >&2
        exit 1
    fi
fi

if [[ ! -f "${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake" ]]; then
    echo "ERROR: Invalid ANDROID_NDK_HOME='${ANDROID_NDK_HOME}'" >&2
    exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
HOST_TAG="${HOST_OS}-x86_64"
TOOLCHAIN_BIN="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/${HOST_TAG}/bin"
if [[ ! -d "${TOOLCHAIN_BIN}" ]]; then
    echo "ERROR: LLVM toolchain not found at '${TOOLCHAIN_BIN}'" >&2
    exit 1
fi

CMAKE_BIN="${CMAKE_BIN:-$(command -v cmake)}"
NINJA_BIN="${NINJA_BIN:-$(command -v ninja || true)}"

mkdir -p "${WORK_DIR}" "${PREBUILT_DIR}"

# 1. Fetch OpenSSL source once
OPENSSL_SRC="${WORK_DIR}/openssl-${OPENSSL_VERSION}"
if [[ ! -d "${OPENSSL_SRC}" ]]; then
    echo "==> Downloading OpenSSL ${OPENSSL_VERSION}..."
    curl -fsSL "https://github.com/openssl/openssl/releases/download/openssl-${OPENSSL_VERSION}/openssl-${OPENSSL_VERSION}.tar.gz" \
        -o "${WORK_DIR}/openssl.tar.gz"
    tar -xzf "${WORK_DIR}/openssl.tar.gz" -C "${WORK_DIR}"
    rm -f "${WORK_DIR}/openssl.tar.gz"
fi

# 2. Fetch FreeRDP 3.x source once
FREERDP_SRC="${WORK_DIR}/FreeRDP-${FREERDP_TAG}"
if [[ ! -d "${FREERDP_SRC}" ]]; then
    echo "==> Cloning FreeRDP ${FREERDP_TAG}..."
    git clone --depth 1 --branch "${FREERDP_TAG}" https://github.com/FreeRDP/FreeRDP.git "${FREERDP_SRC}"
fi

build_openssl_for_abi() {
    local abi="$1"
    local prefix="${PREBUILT_DIR}/${abi}"
    if [[ -f "${prefix}/lib/libssl.a" && -f "${prefix}/lib/libcrypto.a" ]]; then
        echo "==> [${abi}] OpenSSL static libs already built; skipping."
        return 0
    fi

    local ssl_target=""
    local extra_ssl_flags=()
    case "${abi}" in
        arm64-v8a)
            ssl_target="android-arm64"
            ;;
        armeabi-v7a)
            ssl_target="android-arm"
            # Avoid ARMv4 asm R_ARM_REL32 relocations against OPENSSL_armcap_P when linking into libvelx_rdp.so
            extra_ssl_flags+=(no-asm)
            ;;
        *)
            echo "ERROR: Unsupported ABI '${abi}'" >&2
            exit 1
            ;;
    esac

    local build_dir="${WORK_DIR}/build-openssl-${abi}"
    rm -rf "${build_dir}"
    mkdir -p "${build_dir}"

    echo "==> [${abi}] Building static OpenSSL ${OPENSSL_VERSION} (${ssl_target})..."
    pushd "${build_dir}" >/dev/null
    ANDROID_NDK_ROOT="${ANDROID_NDK_HOME}" \
    PATH="${TOOLCHAIN_BIN}:${PATH}" \
        "${OPENSSL_SRC}/Configure" "${ssl_target}" \
        -D__ANDROID_API__="${ANDROID_API}" \
        -fPIC \
        ${extra_ssl_flags[@]+"${extra_ssl_flags[@]}"} \
        no-shared \
        no-tests \
        no-ui-console \
        no-apps \
        no-docs \
        --prefix="${prefix}" \
        --openssldir="${prefix}/ssl"

    ANDROID_NDK_ROOT="${ANDROID_NDK_HOME}" \
    PATH="${TOOLCHAIN_BIN}:${PATH}" \
        make -j"${JOBS}" build_libs

    ANDROID_NDK_ROOT="${ANDROID_NDK_HOME}" \
    PATH="${TOOLCHAIN_BIN}:${PATH}" \
        make install_dev
    popd >/dev/null
}

build_freerdp_for_abi() {
    local abi="$1"
    local prefix="${PREBUILT_DIR}/${abi}"
    if [[ -f "${prefix}/lib/libfreerdp3.a" && -f "${prefix}/lib/libfreerdp-client3.a" && -f "${prefix}/lib/libwinpr3.a" ]]; then
        echo "==> [${abi}] FreeRDP 3 static libs already built; skipping."
        return 0
    fi

    local build_dir="${WORK_DIR}/build-freerdp-${abi}"
    rm -rf "${build_dir}"
    mkdir -p "${build_dir}"

    local gen_args=()
    if [[ -n "${NINJA_BIN}" ]]; then
        gen_args=(-G "Ninja" "-DCMAKE_MAKE_PROGRAM=${NINJA_BIN}")
    fi

    echo "==> [${abi}] Configuring & building static FreeRDP ${FREERDP_TAG} (WITH_MEDIACODEC=ON)..."
    "${CMAKE_BIN}" \
        -S "${FREERDP_SRC}" \
        -B "${build_dir}" \
        "${gen_args[@]}" \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_INSTALL_PREFIX="${prefix}" \
        -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK_HOME}/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="${abi}" \
        -DANDROID_PLATFORM="android-${ANDROID_API}" \
        -DANDROID_STL=c++_static \
        -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
        -DBUILD_SHARED_LIBS=OFF \
        -DBUILD_TESTING=OFF \
        -DWITH_CLIENT=ON \
        -DWITH_CLIENT_COMMON=ON \
        -DWITH_CLIENT_INTERFACE=OFF \
        -DWITH_CLIENT_SDL=OFF \
        -DWITH_SERVER=OFF \
        -DWITH_SHADOW=OFF \
        -DWITH_PROXY=OFF \
        -DWITH_SAMPLE=OFF \
        -DWITH_MANPAGES=OFF \
        -DWITH_MEDIACODEC=ON \
        -DWITH_GFX_H264=ON \
        -DWITH_OPENSSL=ON \
        -DWITH_ZLIB=ON \
        -DWITH_AAD=OFF \
        -DWITH_CJSON=OFF \
        -DWITH_WINPR_JSON=OFF \
        -DWITH_JSON_DISABLED=ON \
        -DWITH_URIPARSER=OFF \
        -DWITH_FFMPEG=OFF \
        -DWITH_DSP_FFMPEG=OFF \
        -DWITH_SWSCALE=OFF \
        -DWITH_CAIRO=OFF \
        -DWITH_ICU=OFF \
        -DWITH_PCSC=OFF \
        -DWITH_CUPS=OFF \
        -DWITH_ALSA=OFF \
        -DWITH_PULSE=OFF \
        -DWITH_OSS=OFF \
        -DWITH_FUSE=OFF \
        -DWITH_KERBEROS=OFF \
        -DWITH_KRB5=OFF \
        -DWITH_PKCS11=OFF \
        -DWITH_SMARTCARD_EMULATE=OFF \
        -DWITH_OPENSLES=OFF \
        -DWITH_AAUDIO=OFF \
        -DWITH_VERBOSE_WINPR_ASSERT=OFF \
        -DCHANNEL_REMDESK=OFF \
        -DCHANNEL_REMDESK_CLIENT=OFF \
        -DCHANNEL_URBDRC=OFF \
        -DCHANNEL_PRINTER=OFF \
        -DCHANNEL_SMARTCARD=OFF \
        -DCHANNEL_SERIAL=OFF \
        -DCHANNEL_PARALLEL=OFF \
        -DOPENSSL_ROOT_DIR="${prefix}" \
        -DOPENSSL_INCLUDE_DIR="${prefix}/include" \
        -DOPENSSL_SSL_LIBRARY="${prefix}/lib/libssl.a" \
        -DOPENSSL_CRYPTO_LIBRARY="${prefix}/lib/libcrypto.a" \
        -DOPENSSL_USE_STATIC_LIBS=ON \
        -DCMAKE_FIND_ROOT_PATH="${prefix}"

    "${CMAKE_BIN}" --build "${build_dir}" --parallel "${JOBS}"
    "${CMAKE_BIN}" --install "${build_dir}"

    # Verify essential static archives exist
    for lib in libfreerdp-client3.a libfreerdp3.a libwinpr3.a libssl.a libcrypto.a; do
        if [[ ! -f "${prefix}/lib/${lib}" ]]; then
            echo "ERROR: Missing expected static library '${prefix}/lib/${lib}'" >&2
            exit 1
        fi
    done
    echo "==> [${abi}] Static FreeRDP + OpenSSL ready at ${prefix}"
}

for abi in ${ABIS}; do
    build_openssl_for_abi "${abi}"
    build_freerdp_for_abi "${abi}"
done

echo "==> All static native dependencies built successfully in ${PREBUILT_DIR}"
