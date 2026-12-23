#include "velx_rdp_engine.h"

#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstring>

#include <freerdp/channels/channels.h>
#include <freerdp/channels/rdpgfx.h>
#include <freerdp/client/channels.h>
#include <freerdp/client/cmdline.h>
#include <freerdp/codec/color.h>
#include <freerdp/constants.h>
#include <freerdp/error.h>
#include <freerdp/gdi/gdi.h>
#include <freerdp/gdi/gfx.h>
#include <freerdp/input.h>
#include <freerdp/settings.h>
#include <winpr/handle.h>
#include <winpr/synch.h>

#define LOG_TAG "VELX_RDP"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace velx {

namespace {

inline VelxRdpSession* getSessionFromContext(rdpContext* context) {
    if (!context) return nullptr;
    auto* velxCtx = reinterpret_cast<VelxRdpContext*>(context);
    return velxCtx->session;
}

BOOL cbLoadChannels(freerdp* instance) {
    auto* session = instance ? getSessionFromContext(instance->context) : nullptr;
    return session ? session->onLoadChannels(instance) : FALSE;
}

BOOL cbPreConnect(freerdp* instance) {
    auto* session = instance ? getSessionFromContext(instance->context) : nullptr;
    return session ? session->onPreConnect(instance) : FALSE;
}

BOOL cbPostConnect(freerdp* instance) {
    auto* session = instance ? getSessionFromContext(instance->context) : nullptr;
    return session ? session->onPostConnect(instance) : FALSE;
}

void cbPostDisconnect(freerdp* instance) {
    auto* session = instance ? getSessionFromContext(instance->context) : nullptr;
    if (session) {
        session->onPostDisconnect(instance);
    }
}

BOOL cbEndPaint(rdpContext* context) {
    auto* session = getSessionFromContext(context);
    return session ? session->onEndPaint(context) : TRUE;
}

BOOL cbDesktopResize(rdpContext* context) {
    auto* session = getSessionFromContext(context);
    return session ? session->onDesktopResize(context) : TRUE;
}

void cbChannelConnected(void* context, const ChannelConnectedEventArgs* e) {
    auto* rdpCtx = reinterpret_cast<rdpContext*>(context);
    auto* session = getSessionFromContext(rdpCtx);
    if (session) {
        session->onChannelConnected(rdpCtx, e);
    }
}

void cbChannelDisconnected(void* context, const ChannelDisconnectedEventArgs* e) {
    auto* rdpCtx = reinterpret_cast<rdpContext*>(context);
    auto* session = getSessionFromContext(rdpCtx);
    if (session) {
        session->onChannelDisconnected(rdpCtx, e);
    }
}

// Auto-accept self-signed certificates for gaming hosts (LAN, ngrok, Playit, FRP, Tailscale).
// Return 2 = accept for this session without writing known_hosts to Android storage.
DWORD cbVerifyCertificateEx(
    freerdp* /*instance*/,
    const char* /*host*/,
    UINT16 /*port*/,
    const char* /*common_name*/,
    const char* /*subject*/,
    const char* /*issuer*/,
    const char* /*fingerprint*/,
    DWORD /*flags*/) {
    return 2;
}

DWORD cbVerifyChangedCertificateEx(
    freerdp* /*instance*/,
    const char* /*host*/,
    UINT16 /*port*/,
    const char* /*common_name*/,
    const char* /*subject*/,
    const char* /*issuer*/,
    const char* /*new_fingerprint*/,
    const char* /*old_subject*/,
    const char* /*old_issuer*/,
    const char* /*old_fingerprint*/,
    DWORD /*flags*/) {
    return 2;
}

} // namespace

VelxRdpSession::VelxRdpSession(JavaVM* jvm, jobject callbackGlobalRef)
    : jvm_(jvm), callbackRef_(callbackGlobalRef) {
    if (jvm_ && callbackRef_) {
        JNIEnv* env = nullptr;
        if (jvm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK && env) {
            jclass cls = env->GetObjectClass(callbackRef_);
            if (cls) {
                onStateChangedMethod_ = env->GetMethodID(cls, "onStateChanged", "(ILjava/lang/String;)V");
                onDesktopResizedMethod_ = env->GetMethodID(cls, "onDesktopResized", "(II)V");
                env->DeleteLocalRef(cls);
            }
        }
    }
    stopEvent_ = CreateEvent(nullptr, TRUE, FALSE, nullptr);
}

VelxRdpSession::~VelxRdpSession() {
    disconnect();

    if (stopEvent_) {
        CloseHandle(stopEvent_);
        stopEvent_ = nullptr;
    }

    {
        std::lock_guard<std::mutex> lock(surfaceMutex_);
        if (window_) {
            ANativeWindow_release(window_);
            window_ = nullptr;
        }
    }

    if (jvm_ && callbackRef_) {
        JNIEnv* env = nullptr;
        bool attached = false;
        jint status = jvm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
        if (status == JNI_EDETACHED) {
            if (jvm_->AttachCurrentThread(&env, nullptr) == JNI_OK) {
                attached = true;
            }
        }
        if (env) {
            env->DeleteGlobalRef(callbackRef_);
            callbackRef_ = nullptr;
        }
        if (attached) {
            jvm_->DetachCurrentThread();
        }
    }
}

bool VelxRdpSession::connect(const ConnectConfig& config) {
    if (running_.exchange(true)) {
        return false;
    }
    stopRequested_.store(false);
    connected_.store(false);
    if (stopEvent_) {
        ResetEvent(stopEvent_);
    }

    desktopWidth_.store(config.width);
    desktopHeight_.store(config.height);
    virtualCursorX_ = static_cast<float>(config.width) * 0.5f;
    virtualCursorY_ = static_cast<float>(config.height) * 0.5f;
    residualDeltaX_ = 0.0f;
    residualDeltaY_ = 0.0f;

    workerThread_ = std::thread(&VelxRdpSession::runSessionLoop, this, config);
    return true;
}

void VelxRdpSession::disconnect() {
    stopRequested_.store(true);
    if (stopEvent_) {
        SetEvent(stopEvent_);
    }

    {
        std::lock_guard<std::mutex> lock(inputMutex_);
        if (instance_ && instance_->context) {
            freerdp_abort_connect_context(instance_->context);
        }
    }

    if (workerThread_.joinable()) {
        workerThread_.join();
    }

    running_.store(false);
    connected_.store(false);
}

void VelxRdpSession::setSurface(ANativeWindow* window) {
    std::lock_guard<std::mutex> lock(surfaceMutex_);
    if (window_ == window) {
        return;
    }
    if (window_) {
        ANativeWindow_release(window_);
        window_ = nullptr;
    }
    window_ = window;
    surfaceWidth_ = 0;
    surfaceHeight_ = 0;
    if (window_) {
        ANativeWindow_acquire(window_);
        uint32_t w = desktopWidth_.load();
        uint32_t h = desktopHeight_.load();
        if (w > 0 && h > 0) {
            updateWindowGeometryLocked(w, h);
        }
    }
}

void VelxRdpSession::updateWindowGeometryLocked(uint32_t width, uint32_t height) {
    if (!window_ || width == 0 || height == 0) return;
    if (surfaceWidth_ != width || surfaceHeight_ != height) {
        ANativeWindow_setBuffersGeometry(
            window_,
            static_cast<int32_t>(width),
            static_cast<int32_t>(height),
            WINDOW_FORMAT_RGBX_8888
        );
        surfaceWidth_ = width;
        surfaceHeight_ = height;
    }
}

void VelxRdpSession::configureGamingSettings(rdpSettings* settings, const ConnectConfig& config, RdpCompatTier tier) {
    // Target host & credentials
    freerdp_settings_set_string(settings, FreeRDP_ClientHostname, "VELXID");
    freerdp_settings_set_string(settings, FreeRDP_ServerHostname, config.host.c_str());
    freerdp_settings_set_uint32(settings, FreeRDP_ServerPort, config.port);
    if (!config.username.empty()) {
        freerdp_settings_set_string(settings, FreeRDP_Username, config.username.c_str());
    }
    if (!config.password.empty()) {
        freerdp_settings_set_string(settings, FreeRDP_Password, config.password.c_str());
    }
    if (!config.domain.empty()) {
        freerdp_settings_set_string(settings, FreeRDP_Domain, config.domain.c_str());
    }

    // Resolution & 32-bit RGBX surface
    uint32_t alignedW = (config.width + 1u) & ~1u;
    uint32_t alignedH = (config.height + 1u) & ~1u;
    freerdp_settings_set_uint32(settings, FreeRDP_DesktopWidth, alignedW);
    freerdp_settings_set_uint32(settings, FreeRDP_DesktopHeight, alignedH);
    freerdp_settings_set_uint32(settings, FreeRDP_ColorDepth, 32);

    const bool hasCredentials = !config.username.empty();
    const bool useUdp = (tier == RdpCompatTier::GAMING_UDP_H264);
    const bool useGfx = (tier != RdpCompatTier::LEGACY_MINIMAL_RDP);

    // Tier 1: UDP Multitransport + H.264/AVC420 + NLA/TLS/RDP
    // Tier 2: Pure TCP + H.264/AVC420 + TLS/RDP (fixes xrdp, RDP Wrapper, non-NLA, strict tunnels)
    // Tier 3: Legacy Standard RDP Security + Software GDI (fixes old Windows Server / VRDP / minimal xrdp)
    freerdp_settings_set_bool(settings, FreeRDP_SupportMultitransport, useUdp ? TRUE : FALSE);
    if (useUdp) {
        freerdp_settings_set_uint32(
            settings,
            FreeRDP_MultitransportFlags,
            TRANSPORT_TYPE_UDP_FECR | TRANSPORT_TYPE_UDP_FECL | TRANSPORT_TYPE_UDP_PREFERRED
        );
    } else {
        freerdp_settings_set_uint32(settings, FreeRDP_MultitransportFlags, 0);
    }
    freerdp_settings_set_bool(settings, FreeRDP_TcpKeepAlive, TRUE);
    freerdp_settings_set_uint32(settings, FreeRDP_TcpAckTimeout, 30000);

    // RDPGFX + Hardware H.264 / AVC420 pipeline (backed by libmediandk AMediaCodec)
    freerdp_settings_set_bool(settings, FreeRDP_SupportDynamicChannels, useGfx ? TRUE : FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_SupportGraphicsPipeline, useGfx ? TRUE : FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_GfxH264, useGfx ? TRUE : FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_GfxAVC444, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_GfxAVC444v2, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_GfxThinClient, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_GfxSmallCache, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_GfxProgressive, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_RemoteFxCodec, useGfx ? TRUE : FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_NSCodec, useGfx ? TRUE : FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_FastPathOutput, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_FastPathInput, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_FrameMarkerCommandEnabled, useGfx ? TRUE : FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_SurfaceFrameMarkerEnabled, useGfx ? TRUE : FALSE);

    // Let server capability negotiation populate FreeRDP_HasRelativeMouseEvent naturally.
    freerdp_settings_set_bool(settings, FreeRDP_HasExtendedMouseEvent, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_HasHorizontalWheel, TRUE);

    // Strip Windows desktop visual bloat for minimum frame latency
    freerdp_settings_set_bool(settings, FreeRDP_DisableWallpaper, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_DisableFullWindowDrag, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_DisableMenuAnims, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_DisableThemes, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_AllowFontSmoothing, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_AllowDesktopComposition, FALSE);
    freerdp_settings_set_uint32(
        settings,
        FreeRDP_PerformanceFlags,
        PERF_DISABLE_WALLPAPER |
        PERF_DISABLE_FULLWINDOWDRAG |
        PERF_DISABLE_MENUANIMATIONS |
        PERF_DISABLE_THEMING |
        PERF_DISABLE_CURSOR_SHADOW |
        PERF_DISABLE_CURSORSETTINGS
    );

    // Security & auto-accept self-signed certificates across all RDP server types
    freerdp_settings_set_bool(settings, FreeRDP_IgnoreCertificate, TRUE);
    switch (tier) {
        case RdpCompatTier::GAMING_UDP_H264:
            freerdp_settings_set_bool(settings, FreeRDP_NegotiateSecurityLayer, TRUE);
            freerdp_settings_set_bool(settings, FreeRDP_NlaSecurity, hasCredentials ? TRUE : FALSE);
            freerdp_settings_set_bool(settings, FreeRDP_TlsSecurity, TRUE);
            freerdp_settings_set_bool(settings, FreeRDP_RdpSecurity, TRUE);
            freerdp_settings_set_bool(settings, FreeRDP_UseRdpSecurityLayer, FALSE);
            break;
        case RdpCompatTier::COMPAT_TCP_TLS_RDP:
            freerdp_settings_set_bool(settings, FreeRDP_NegotiateSecurityLayer, TRUE);
            freerdp_settings_set_bool(settings, FreeRDP_NlaSecurity, FALSE);
            freerdp_settings_set_bool(settings, FreeRDP_TlsSecurity, TRUE);
            freerdp_settings_set_bool(settings, FreeRDP_RdpSecurity, TRUE);
            freerdp_settings_set_bool(settings, FreeRDP_UseRdpSecurityLayer, FALSE);
            break;
        case RdpCompatTier::LEGACY_MINIMAL_RDP:
            freerdp_settings_set_bool(settings, FreeRDP_NegotiateSecurityLayer, FALSE);
            freerdp_settings_set_bool(settings, FreeRDP_NlaSecurity, FALSE);
            freerdp_settings_set_bool(settings, FreeRDP_TlsSecurity, FALSE);
            freerdp_settings_set_bool(settings, FreeRDP_RdpSecurity, TRUE);
            freerdp_settings_set_bool(settings, FreeRDP_UseRdpSecurityLayer, TRUE);
            break;
    }

    // Disable unnecessary redirection overhead (drives, printers, smartcards, clipboard)
    freerdp_settings_set_bool(settings, FreeRDP_RedirectClipboard, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_RedirectPrinters, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_RedirectSmartCards, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_RedirectDrives, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_RedirectHomeDrive, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_AudioPlayback, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_AudioCapture, FALSE);

    freerdp_settings_set_bool(settings, FreeRDP_SoftwareGdi, TRUE);
    freerdp_settings_set_bool(settings, FreeRDP_AsyncUpdate, FALSE);
    freerdp_settings_set_bool(settings, FreeRDP_AsyncChannels, FALSE);
}

bool VelxRdpSession::shouldTryNextTier(uint32_t errCode) {
    switch (errCode) {
        case FREERDP_ERROR_DNS_NAME_NOT_FOUND:
        case FREERDP_ERROR_CONNECT_FAILED:
        case FREERDP_ERROR_CONNECT_CANCELLED:
            return false;
        default:
            return true;
    }
}

BOOL VelxRdpSession::onLoadChannels(freerdp* instance) {
    if (!instance || !instance->context) return FALSE;
    if (!freerdp_client_load_addins(instance->context->channels, instance->context->settings)) {
        LOGW("freerdp_client_load_addins returned FALSE; continuing with fallback graphics");
    }
    return TRUE;
}

BOOL VelxRdpSession::onPreConnect(freerdp* instance) {
    if (!instance || !instance->context) return FALSE;
    rdpContext* context = instance->context;

    PubSub_SubscribeChannelConnected(context->pubSub, cbChannelConnected);
    PubSub_SubscribeChannelDisconnected(context->pubSub, cbChannelDisconnected);
    return TRUE;
}

BOOL VelxRdpSession::onPostConnect(freerdp* instance) {
    if (!instance || !instance->context) return FALSE;
    rdpContext* context = instance->context;

    // Direct PIXEL_FORMAT_RGBX32 matches Android WINDOW_FORMAT_RGBX_8888 with zero swizzle
    if (!gdi_init(instance, PIXEL_FORMAT_RGBX32)) {
        LOGE("gdi_init(PIXEL_FORMAT_RGBX32) failed");
        return FALSE;
    }

    if (context->update) {
        context->update->EndPaint = cbEndPaint;
        context->update->DesktopResize = cbDesktopResize;
    }

    rdpGdi* gdi = context->gdi;
    if (gdi) {
        uint32_t w = static_cast<uint32_t>(gdi->width);
        uint32_t h = static_cast<uint32_t>(gdi->height);
        desktopWidth_.store(w);
        desktopHeight_.store(h);
        virtualCursorX_ = static_cast<float>(w) * 0.5f;
        virtualCursorY_ = static_cast<float>(h) * 0.5f;

        {
            std::lock_guard<std::mutex> lock(surfaceMutex_);
            updateWindowGeometryLocked(w, h);
        }
        notifyDesktopResized(static_cast<int32_t>(w), static_cast<int32_t>(h));
    }

    connected_.store(true);
    notifyState(SessionState::CONNECTED, "Terhubung");
    return TRUE;
}

void VelxRdpSession::onPostDisconnect(freerdp* instance) {
    connected_.store(false);
    if (!instance || !instance->context) return;

    rdpContext* context = instance->context;
    PubSub_UnsubscribeChannelConnected(context->pubSub, cbChannelConnected);
    PubSub_UnsubscribeChannelDisconnected(context->pubSub, cbChannelDisconnected);

    if (context->gdi) {
        gdi_free(instance);
    }
}

void VelxRdpSession::onChannelConnected(rdpContext* context, const ChannelConnectedEventArgs* args) {
    if (!context || !args || !args->name) return;
    if (std::strcmp(args->name, RDPGFX_DVC_CHANNEL_NAME) == 0) {
        auto* gfx = reinterpret_cast<RdpgfxClientContext*>(args->pInterface);
        if (context->gdi && gfx) {
            gdi_graphics_pipeline_init(context->gdi, gfx);
            LOGI("RDPGFX hardware graphics pipeline initialized");
        }
    } else {
        freerdp_client_OnChannelConnectedEventHandler(context, args);
    }
}

void VelxRdpSession::onChannelDisconnected(rdpContext* context, const ChannelDisconnectedEventArgs* args) {
    if (!context || !args || !args->name) return;
    if (std::strcmp(args->name, RDPGFX_DVC_CHANNEL_NAME) == 0) {
        auto* gfx = reinterpret_cast<RdpgfxClientContext*>(args->pInterface);
        if (context->gdi && gfx) {
            gdi_graphics_pipeline_uninit(context->gdi, gfx);
        }
    } else {
        freerdp_client_OnChannelDisconnectedEventHandler(context, args);
    }
}

BOOL VelxRdpSession::onDesktopResize(rdpContext* context) {
    if (!context || !context->gdi || !context->settings) return TRUE;

    uint32_t newW = freerdp_settings_get_uint32(context->settings, FreeRDP_DesktopWidth);
    uint32_t newH = freerdp_settings_get_uint32(context->settings, FreeRDP_DesktopHeight);
    if (newW == 0 || newH == 0) return TRUE;

    if (!gdi_resize(context->gdi, newW, newH)) {
        LOGE("gdi_resize(%u, %u) failed", newW, newH);
        return FALSE;
    }

    desktopWidth_.store(newW);
    desktopHeight_.store(newH);
    virtualCursorX_ = std::clamp(virtualCursorX_, 0.0f, static_cast<float>(newW - 1));
    virtualCursorY_ = std::clamp(virtualCursorY_, 0.0f, static_cast<float>(newH - 1));

    {
        std::lock_guard<std::mutex> lock(surfaceMutex_);
        updateWindowGeometryLocked(newW, newH);
    }
    notifyDesktopResized(static_cast<int32_t>(newW), static_cast<int32_t>(newH));
    return TRUE;
}

BOOL VelxRdpSession::onEndPaint(rdpContext* context) {
    if (!context || !context->gdi) return TRUE;
    rdpGdi* gdi = context->gdi;
    if (gdi->suppressOutput) return TRUE;

    if (gdi->primary && gdi->primary->hdc && gdi->primary->hdc->hwnd &&
        gdi->primary->hdc->hwnd->invalid) {
        if (gdi->primary->hdc->hwnd->invalid->null) {
            return TRUE;
        }
        gdi->primary->hdc->hwnd->invalid->null = TRUE;
        gdi->primary->hdc->hwnd->ninvalid = 0;
    }

    // Immediate uncapped frame presentation directly to ANativeWindow (no sleep / no throttle)
    presentFrameToSurface(gdi);
    return TRUE;
}

void VelxRdpSession::presentFrameToSurface(rdpGdi* gdi) {
    if (!gdi || !gdi->primary_buffer || gdi->width <= 0 || gdi->height <= 0) return;

    std::lock_guard<std::mutex> lock(surfaceMutex_);
    if (!window_) return;

    const uint32_t srcW = static_cast<uint32_t>(gdi->width);
    const uint32_t srcH = static_cast<uint32_t>(gdi->height);
    updateWindowGeometryLocked(srcW, srcH);

    ANativeWindow_Buffer outBuffer;
    if (ANativeWindow_lock(window_, &outBuffer, nullptr) != 0) {
        return;
    }

    const uint8_t* src = static_cast<const uint8_t*>(gdi->primary_buffer);
    uint8_t* dst = static_cast<uint8_t*>(outBuffer.bits);
    const uint32_t srcStride = gdi->stride;
    const uint32_t dstStride = static_cast<uint32_t>(outBuffer.stride) * 4u;
    const uint32_t copyHeight = std::min(srcH, static_cast<uint32_t>(outBuffer.height));
    const uint32_t copyRowBytes = std::min(srcW, static_cast<uint32_t>(outBuffer.width)) * 4u;

    if (srcStride == dstStride && copyRowBytes == srcStride) {
        // Single fast contiguous memcpy when buffer strides match
        std::memcpy(dst, src, static_cast<size_t>(copyRowBytes) * copyHeight);
    } else {
        for (uint32_t y = 0; y < copyHeight; ++y) {
            std::memcpy(dst + static_cast<size_t>(y) * dstStride,
                        src + static_cast<size_t>(y) * srcStride,
                        copyRowBytes);
        }
    }

    ANativeWindow_unlockAndPost(window_);
}

void VelxRdpSession::runSessionLoop(ConnectConfig config) {
    const RdpCompatTier tiers[] = {
        RdpCompatTier::GAMING_UDP_H264,
        RdpCompatTier::COMPAT_TCP_TLS_RDP,
        RdpCompatTier::LEGACY_MINIMAL_RDP
    };
    const char* tierLabels[] = {
        "Gaming UDP/H.264",
        "Kompatibel TCP/TLS (xrdp/Tunnel)",
        "Legacy Standard RDP"
    };

    freerdp* instance = nullptr;
    UINT32 lastErrCode = FREERDP_ERROR_SUCCESS;
    std::string lastErrMsg = "Gagal terhubung ke server RDP";

    for (int t = 0; t < 3 && !stopRequested_.load(); ++t) {
        notifyState(
            SessionState::CONNECTING,
            "Menghubungkan ke " + config.host + ":" + std::to_string(config.port) + " · " + tierLabels[t]
        );

        freerdp* candidate = freerdp_new();
        if (!candidate) {
            notifyState(SessionState::ERROR, "Gagal alokasi engine FreeRDP");
            running_.store(false);
            return;
        }

        candidate->ContextSize = sizeof(VelxRdpContext);
        candidate->LoadChannels = cbLoadChannels;
        candidate->PreConnect = cbPreConnect;
        candidate->PostConnect = cbPostConnect;
        candidate->PostDisconnect = cbPostDisconnect;
        candidate->VerifyCertificateEx = cbVerifyCertificateEx;
        candidate->VerifyChangedCertificateEx = cbVerifyChangedCertificateEx;

        if (!freerdp_context_new(candidate)) {
            freerdp_free(candidate);
            notifyState(SessionState::ERROR, "Gagal inisialisasi konteks RDP");
            running_.store(false);
            return;
        }

        auto* velxCtx = reinterpret_cast<VelxRdpContext*>(candidate->context);
        velxCtx->session = this;

        configureGamingSettings(candidate->context->settings, config, tiers[t]);

        {
            std::lock_guard<std::mutex> lock(inputMutex_);
            instance_ = candidate;
        }

        if (freerdp_connect(candidate)) {
            instance = candidate;
            break;
        }

        lastErrCode = freerdp_get_last_error(candidate->context);
        const char* errDesc = freerdp_get_last_error_string(lastErrCode);
        lastErrMsg = (errDesc && errDesc[0] != '\0')
            ? std::string(errDesc)
            : "Gagal terhubung ke server RDP";

        LOGW("RDP tier %d (%s) failed: 0x%08X (%s)", t, tierLabels[t], lastErrCode, lastErrMsg.c_str());

        {
            std::lock_guard<std::mutex> lock(inputMutex_);
            instance_ = nullptr;
        }
        freerdp_context_free(candidate);
        freerdp_free(candidate);

        if (stopRequested_.load() || !shouldTryNextTier(lastErrCode)) {
            break;
        }
    }

    if (!instance) {
        std::string msg = stopRequested_.load() ? "Koneksi dibatalkan" : lastErrMsg;
        notifyState(stopRequested_.load() ? SessionState::DISCONNECTED : SessionState::ERROR, msg);
        running_.store(false);
        return;
    }

    // Event-driven network loop: blocks on OS socket handles and processes frames immediately
    // with zero artificial FPS limit or sleep calls.
    HANDLE handles[64];
    while (!stopRequested_.load() && !freerdp_shall_disconnect_context(instance->context)) {
        DWORD nCount = freerdp_get_event_handles(instance->context, handles, 63);
        if (nCount == 0) {
            LOGE("freerdp_get_event_handles failed");
            break;
        }
        if (stopEvent_) {
            handles[nCount++] = stopEvent_;
        }

        DWORD waitStatus = WaitForMultipleObjects(nCount, handles, FALSE, INFINITE);
        if (waitStatus == WAIT_FAILED) {
            LOGE("WaitForMultipleObjects failed");
            break;
        }

        if (stopRequested_.load()) {
            break;
        }

        if (!freerdp_check_event_handles(instance->context)) {
            if (freerdp_get_last_error(instance->context) == FREERDP_ERROR_SUCCESS) {
                LOGI("Session closed cleanly by server");
            } else {
                LOGE("freerdp_check_event_handles error: 0x%08X", freerdp_get_last_error(instance->context));
            }
            break;
        }
    }

    UINT32 finalErr = freerdp_get_last_error(instance->context);
    const char* finalErrStr = freerdp_get_last_error_string(finalErr);

    freerdp_disconnect(instance);

    {
        std::lock_guard<std::mutex> lock(inputMutex_);
        instance_ = nullptr;
    }

    freerdp_context_free(instance);
    freerdp_free(instance);

    connected_.store(false);
    running_.store(false);

    if (!stopRequested_.load() && finalErr != FREERDP_ERROR_SUCCESS &&
        finalErr != ERRINFO_LOGOFF_BY_USER && finalErr != ERRINFO_RPC_INITIATED_DISCONNECT) {
        std::string errMsg = (finalErrStr && finalErrStr[0] != '\0')
            ? std::string(finalErrStr)
            : "Koneksi terputus";
        notifyState(SessionState::ERROR, errMsg);
    } else {
        notifyState(SessionState::DISCONNECTED, "Koneksi diputus");
    }
}

void VelxRdpSession::sendKeyEvent(uint16_t scancode, bool extended, bool pressed) {
    if (!connected_.load()) return;
    std::lock_guard<std::mutex> lock(inputMutex_);
    if (!instance_ || !instance_->context || !instance_->context->input) return;

    UINT16 flags = pressed ? KBD_FLAGS_DOWN : KBD_FLAGS_RELEASE;
    if (extended) {
        flags |= KBD_FLAGS_EXTENDED;
    }
    freerdp_input_send_keyboard_event(instance_->context->input, flags, scancode);
}

void VelxRdpSession::sendUnicodeEvent(uint16_t codepoint) {
    if (!connected_.load()) return;
    std::lock_guard<std::mutex> lock(inputMutex_);
    if (!instance_ || !instance_->context || !instance_->context->input) return;

    freerdp_input_send_unicode_keyboard_event(instance_->context->input, KBD_FLAGS_DOWN, codepoint);
    freerdp_input_send_unicode_keyboard_event(instance_->context->input, KBD_FLAGS_RELEASE, codepoint);
}

void VelxRdpSession::sendMouseAbsolute(int32_t x, int32_t y, uint16_t flags) {
    if (!connected_.load()) return;
    std::lock_guard<std::mutex> lock(inputMutex_);
    if (!instance_ || !instance_->context || !instance_->context->input) return;

    uint32_t w = desktopWidth_.load();
    uint32_t h = desktopHeight_.load();
    if (w == 0 || h == 0) return;

    int32_t clampedX = std::clamp(x, 0, static_cast<int32_t>(w - 1));
    int32_t clampedY = std::clamp(y, 0, static_cast<int32_t>(h - 1));

    virtualCursorX_ = static_cast<float>(clampedX);
    virtualCursorY_ = static_cast<float>(clampedY);

    freerdp_input_send_mouse_event(
        instance_->context->input,
        flags,
        static_cast<UINT16>(clampedX),
        static_cast<UINT16>(clampedY)
    );
}

void VelxRdpSession::sendMouseRelative(float dx, float dy, uint16_t buttonFlags) {
    if (!connected_.load()) return;
    std::lock_guard<std::mutex> lock(inputMutex_);
    if (!instance_ || !instance_->context || !instance_->context->input || !instance_->context->settings) {
        return;
    }

    // Accumulate sub-pixel movement so low sensitivity (0.1x) still feels smooth and accurate
    residualDeltaX_ += dx;
    residualDeltaY_ += dy;
    int32_t stepX = static_cast<int32_t>(std::trunc(residualDeltaX_));
    int32_t stepY = static_cast<int32_t>(std::trunc(residualDeltaY_));
    residualDeltaX_ -= static_cast<float>(stepX);
    residualDeltaY_ -= static_cast<float>(stepY);

    if (stepX == 0 && stepY == 0 && buttonFlags == 0) {
        return;
    }

    rdpInput* input = instance_->context->input;
    rdpSettings* settings = instance_->context->settings;

    // Prefer native MS-RDPBCGR relative mouse event if negotiated by the server
    if (freerdp_settings_get_bool(settings, FreeRDP_HasRelativeMouseEvent)) {
        INT16 relX = static_cast<INT16>(std::clamp(stepX, -32767, 32767));
        INT16 relY = static_cast<INT16>(std::clamp(stepY, -32767, 32767));
        UINT16 flags = buttonFlags;
        if (relX != 0 || relY != 0) {
            flags |= PTR_FLAGS_MOVE;
        }
        freerdp_input_send_rel_mouse_event(input, flags, relX, relY);
        return;
    }

    // Fallback for standard Windows RDP hosts: high-precision virtual delta with edge recentering
    // so 3D camera look in Roblox & Minecraft can spin 360° continuously without getting stuck.
    const float w = static_cast<float>(desktopWidth_.load());
    const float h = static_cast<float>(desktopHeight_.load());
    if (w <= 4.0f || h <= 4.0f) return;

    float nextX = virtualCursorX_ + static_cast<float>(stepX);
    float nextY = virtualCursorY_ + static_cast<float>(stepY);

    const float margin = 16.0f;
    if (nextX <= margin || nextX >= (w - margin)) {
        nextX = std::clamp(w * 0.5f + static_cast<float>(stepX), margin, w - margin);
    }
    if (nextY <= margin || nextY >= (h - margin)) {
        nextY = std::clamp(h * 0.5f + static_cast<float>(stepY), margin, h - margin);
    }

    virtualCursorX_ = nextX;
    virtualCursorY_ = nextY;

    UINT16 flags = buttonFlags;
    if (stepX != 0 || stepY != 0) {
        flags |= PTR_FLAGS_MOVE;
    }

    freerdp_input_send_mouse_event(
        input,
        flags,
        static_cast<UINT16>(virtualCursorX_),
        static_cast<UINT16>(virtualCursorY_)
    );
}

void VelxRdpSession::sendMouseWheel(int32_t delta, bool horizontal) {
    if (!connected_.load() || delta == 0) return;
    std::lock_guard<std::mutex> lock(inputMutex_);
    if (!instance_ || !instance_->context || !instance_->context->input) return;

    UINT16 flags = horizontal ? PTR_FLAGS_HWHEEL : PTR_FLAGS_WHEEL;
    int32_t clamped = std::clamp(delta, -255, 255);
    if (clamped < 0) {
        flags |= PTR_FLAGS_WHEEL_NEGATIVE;
        flags |= static_cast<UINT16>((-clamped) & WheelRotationMask);
    } else {
        flags |= static_cast<UINT16>(clamped & WheelRotationMask);
    }

    freerdp_input_send_mouse_event(
        instance_->context->input,
        flags,
        static_cast<UINT16>(virtualCursorX_),
        static_cast<UINT16>(virtualCursorY_)
    );
}

void VelxRdpSession::notifyState(SessionState state, const std::string& message) {
    if (!jvm_ || !callbackRef_ || !onStateChangedMethod_) return;

    JNIEnv* env = nullptr;
    bool attached = false;
    jint status = jvm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (jvm_->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) {
            return;
        }
        attached = true;
    } else if (status != JNI_OK || !env) {
        return;
    }

    jstring jMsg = env->NewStringUTF(message.c_str());
    env->CallVoidMethod(callbackRef_, onStateChangedMethod_, static_cast<jint>(state), jMsg);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    env->DeleteLocalRef(jMsg);

    if (attached) {
        jvm_->DetachCurrentThread();
    }
}

void VelxRdpSession::notifyDesktopResized(int32_t width, int32_t height) {
    if (!jvm_ || !callbackRef_ || !onDesktopResizedMethod_) return;

    JNIEnv* env = nullptr;
    bool attached = false;
    jint status = jvm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (jvm_->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) {
            return;
        }
        attached = true;
    } else if (status != JNI_OK || !env) {
        return;
    }

    env->CallVoidMethod(callbackRef_, onDesktopResizedMethod_, static_cast<jint>(width), static_cast<jint>(height));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }

    if (attached) {
        jvm_->DetachCurrentThread();
    }
}

} // namespace velx
