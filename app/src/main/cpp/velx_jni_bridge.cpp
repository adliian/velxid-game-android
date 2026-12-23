#include "velx_rdp_engine.h"

#include <android/native_window_jni.h>
#include <jni.h>

#include <atomic>
#include <cstdlib>
#include <mutex>
#include <string>

#include <freerdp/addin.h>
#include <freerdp/channels/channels.h>
#include <freerdp/client/channels.h>
#include <winpr/ssl.h>

// IMPORTANT NDK LINKER NOTE:
// Do NOT define JNI_OnLoad here! Static linking with libwinpr3.a already exports JNI_OnLoad.
// Defining JNI_OnLoad manually causes `duplicate symbol: JNI_OnLoad`.
// Instead, we capture JavaVM* lazily via env->GetJavaVM(&g_jvm) on session creation.

namespace {

std::atomic<JavaVM*> g_jvm{nullptr};
std::mutex g_initMutex;
bool g_freerdpInitialized = false;

void ensureFreeRdpGlobalInit() {
    std::lock_guard<std::mutex> lock(g_initMutex);
    if (!g_freerdpInitialized) {
        winpr_InitializeSSL(WINPR_SSL_INIT_DEFAULT);
        freerdp_register_addin_provider(freerdp_channels_load_static_addin_entry, 0);
        g_freerdpInitialized = true;
    }
}

std::string jstringToStdString(JNIEnv* env, jstring jstr) {
    if (!jstr) return {};
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return result;
}

inline velx::VelxRdpSession* fromHandle(jlong handle) {
    return reinterpret_cast<velx::VelxRdpSession*>(handle);
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_id_velx_game_rdp_NativeRdpBridge_nativeCreateSession(
    JNIEnv* env,
    jobject /*thiz*/,
    jobject callback,
    jstring homeDir) {
    JavaVM* vm = g_jvm.load();
    if (!vm) {
        if (env->GetJavaVM(&vm) == JNI_OK && vm) {
            g_jvm.store(vm);
        }
    }

    // Android apps do not set POSIX HOME by default; FreeRDP 3 freerdp_settings_new()
    // requires GetKnownPath(KNOWN_PATH_HOME) to succeed or freerdp_context_new() fails.
    std::string homePath = jstringToStdString(env, homeDir);
    if (!homePath.empty()) {
        setenv("HOME", homePath.c_str(), 1);
        setenv("XDG_CONFIG_HOME", homePath.c_str(), 1);
        setenv("XDG_CACHE_HOME", homePath.c_str(), 1);
        setenv("TMPDIR", homePath.c_str(), 1);
    }

    ensureFreeRdpGlobalInit();

    jobject callbackGlobal = callback ? env->NewGlobalRef(callback) : nullptr;
    auto* session = new velx::VelxRdpSession(g_jvm.load(), callbackGlobal);
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jboolean JNICALL
Java_id_velx_game_rdp_NativeRdpBridge_nativeConnect(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jstring host,
    jint port,
    jstring username,
    jstring password,
    jstring domain,
    jint width,
    jint height) {
    auto* session = fromHandle(handle);
    if (!session) return JNI_FALSE;

    velx::ConnectConfig cfg;
    cfg.host = jstringToStdString(env, host);
    cfg.port = static_cast<uint16_t>(port > 0 && port <= 65535 ? port : 3389);
    cfg.username = jstringToStdString(env, username);
    cfg.password = jstringToStdString(env, password);
    cfg.domain = jstringToStdString(env, domain);
    cfg.width = static_cast<uint32_t>(width > 0 ? width : 1280);
    cfg.height = static_cast<uint32_t>(height > 0 ? height : 720);

    return session->connect(cfg) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_id_velx_game_rdp_NativeRdpBridge_nativeSetSurface(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jobject surface) {
    auto* session = fromHandle(handle);
    if (!session) return;

    ANativeWindow* window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    session->setSurface(window);
    if (window) {
        // session->setSurface acquires its own reference; release our local one
        ANativeWindow_release(window);
    }
}

JNIEXPORT void JNICALL
Java_id_velx_game_rdp_NativeRdpBridge_nativeDisconnect(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    auto* session = fromHandle(handle);
    if (session) {
        session->disconnect();
    }
}

JNIEXPORT void JNICALL
Java_id_velx_game_rdp_NativeRdpBridge_nativeDestroySession(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle) {
    auto* session = fromHandle(handle);
    delete session;
}

JNIEXPORT void JNICALL
Java_id_velx_game_rdp_NativeRdpBridge_nativeSendKeyEvent(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint scancode,
    jboolean extended,
    jboolean pressed) {
    auto* session = fromHandle(handle);
    if (session) {
        session->sendKeyEvent(
            static_cast<uint16_t>(scancode & 0xFFFF),
            extended == JNI_TRUE,
            pressed == JNI_TRUE
        );
    }
}

JNIEXPORT void JNICALL
Java_id_velx_game_rdp_NativeRdpBridge_nativeSendUnicodeEvent(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint codepoint) {
    auto* session = fromHandle(handle);
    if (session) {
        session->sendUnicodeEvent(static_cast<uint16_t>(codepoint & 0xFFFF));
    }
}

JNIEXPORT void JNICALL
Java_id_velx_game_rdp_NativeRdpBridge_nativeSendMouseAbsolute(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint x,
    jint y,
    jint flags) {
    auto* session = fromHandle(handle);
    if (session) {
        session->sendMouseAbsolute(x, y, static_cast<uint16_t>(flags & 0xFFFF));
    }
}

JNIEXPORT void JNICALL
Java_id_velx_game_rdp_NativeRdpBridge_nativeSendMouseRelative(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jfloat dx,
    jfloat dy,
    jint buttonFlags) {
    auto* session = fromHandle(handle);
    if (session) {
        session->sendMouseRelative(dx, dy, static_cast<uint16_t>(buttonFlags & 0xFFFF));
    }
}

JNIEXPORT void JNICALL
Java_id_velx_game_rdp_NativeRdpBridge_nativeSendMouseWheel(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint delta,
    jboolean horizontal) {
    auto* session = fromHandle(handle);
    if (session) {
        session->sendMouseWheel(delta, horizontal == JNI_TRUE);
    }
}

} // extern "C"
