#pragma once

#include <android/native_window.h>
#include <jni.h>

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>

#include <freerdp/freerdp.h>
#include <freerdp/client.h>

namespace velx {

// Connection state codes mirrored in Kotlin NativeRdpBridge
enum class SessionState : int32_t {
    IDLE = 0,
    CONNECTING = 1,
    CONNECTED = 2,
    DISCONNECTED = 3,
    ERROR = 4
};

struct ConnectConfig {
    std::string host;
    uint16_t port = 3389;
    std::string username;
    std::string password;
    std::string domain;
    uint32_t width = 1280;
    uint32_t height = 720;
};

class VelxRdpSession;

// Custom FreeRDP 3 context embedding rdpClientContext as the first member
// so FreeRDP 3 common client channel handlers can safely cast rdpContext* -> rdpClientContext*.
struct VelxRdpContext {
    rdpClientContext common;
    VelxRdpSession* session;
};

class VelxRdpSession {
public:
    VelxRdpSession(JavaVM* jvm, jobject callbackGlobalRef);
    ~VelxRdpSession();

    VelxRdpSession(const VelxRdpSession&) = delete;
    VelxRdpSession& operator=(const VelxRdpSession&) = delete;

    // Lifecycle
    bool connect(const ConnectConfig& config);
    void disconnect();

    // Surface management (safe to call from UI thread at any time)
    void setSurface(ANativeWindow* window);

    // Input dispatch (thread-safe)
    void sendKeyEvent(uint16_t scancode, bool extended, bool pressed);
    void sendUnicodeEvent(uint16_t codepoint);
    void sendMouseAbsolute(int32_t x, int32_t y, uint16_t flags);
    void sendMouseRelative(float dx, float dy, uint16_t buttonFlags);
    void sendMouseWheel(int32_t delta, bool horizontal);

    // Internal FreeRDP callbacks
    BOOL onLoadChannels(freerdp* instance);
    BOOL onPreConnect(freerdp* instance);
    BOOL onPostConnect(freerdp* instance);
    void onPostDisconnect(freerdp* instance);
    BOOL onEndPaint(rdpContext* context);
    BOOL onDesktopResize(rdpContext* context);
    void onChannelConnected(rdpContext* context, const ChannelConnectedEventArgs* args);
    void onChannelDisconnected(rdpContext* context, const ChannelDisconnectedEventArgs* args);

private:
    enum class RdpCompatTier : int32_t {
        GAMING_UDP_H264 = 0,
        COMPAT_TCP_TLS_RDP = 1,
        LEGACY_MINIMAL_RDP = 2
    };

    void runSessionLoop(ConnectConfig config);
    void configureGamingSettings(rdpSettings* settings, const ConnectConfig& config, RdpCompatTier tier);
    static bool shouldTryNextTier(uint32_t errCode);
    void presentFrameToSurface(rdpGdi* gdi);
    void updateWindowGeometryLocked(uint32_t width, uint32_t height);

    void notifyState(SessionState state, const std::string& message);
    void notifyDesktopResized(int32_t width, int32_t height);

    JavaVM* jvm_ = nullptr;
    jobject callbackRef_ = nullptr;
    jmethodID onStateChangedMethod_ = nullptr;
    jmethodID onDesktopResizedMethod_ = nullptr;

    std::atomic<bool> running_{false};
    std::atomic<bool> stopRequested_{false};
    std::atomic<bool> connected_{false};

    std::thread workerThread_;

    // Guards FreeRDP instance & input submission
    std::mutex inputMutex_;
    freerdp* instance_ = nullptr;
    HANDLE stopEvent_ = nullptr;

    // Guards ANativeWindow surface rendering
    std::mutex surfaceMutex_;
    ANativeWindow* window_ = nullptr;
    uint32_t surfaceWidth_ = 0;
    uint32_t surfaceHeight_ = 0;

    // Desktop dimensions & virtual cursor state for smooth relative camera look
    std::atomic<uint32_t> desktopWidth_{1280};
    std::atomic<uint32_t> desktopHeight_{720};
    float virtualCursorX_ = 640.0f;
    float virtualCursorY_ = 360.0f;
    float residualDeltaX_ = 0.0f;
    float residualDeltaY_ = 0.0f;
};

} // namespace velx
