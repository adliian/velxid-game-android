package id.velx.game.rdp

import android.view.Surface

/**
 * Direct JNI bridge to libvelx_rdp.so (FreeRDP 3.x + static OpenSSL + AMediaCodec).
 */
class NativeRdpBridge(callback: Callback, homeDir: String) {

    interface Callback {
        fun onStateChanged(stateCode: Int, message: String)
        fun onDesktopResized(width: Int, height: Int)
    }

    @Volatile
    private var nativeHandle: Long = nativeCreateSession(callback, homeDir)

    fun connect(
        host: String,
        port: Int,
        username: String,
        password: String,
        domain: String,
        width: Int,
        height: Int
    ): Boolean {
        val h = nativeHandle
        if (h == 0L) return false
        return nativeConnect(h, host, port, username, password, domain, width, height)
    }

    fun setSurface(surface: Surface?) {
        val h = nativeHandle
        if (h != 0L) nativeSetSurface(h, surface)
    }

    fun disconnect() {
        val h = nativeHandle
        if (h != 0L) nativeDisconnect(h)
    }

    fun destroy() {
        val h = nativeHandle
        if (h != 0L) {
            nativeHandle = 0L
            nativeDestroySession(h)
        }
    }

    fun sendKey(scancode: Int, extended: Boolean, pressed: Boolean) {
        val h = nativeHandle
        if (h != 0L) nativeSendKeyEvent(h, scancode, extended, pressed)
    }

    fun sendUnicode(codepoint: Int) {
        val h = nativeHandle
        if (h != 0L) nativeSendUnicodeEvent(h, codepoint)
    }

    fun sendMouseAbsolute(x: Int, y: Int, flags: Int) {
        val h = nativeHandle
        if (h != 0L) nativeSendMouseAbsolute(h, x, y, flags)
    }

    fun sendMouseRelative(dx: Float, dy: Float, buttonFlags: Int) {
        val h = nativeHandle
        if (h != 0L) nativeSendMouseRelative(h, dx, dy, buttonFlags)
    }

    fun sendMouseWheel(delta: Int, horizontal: Boolean = false) {
        val h = nativeHandle
        if (h != 0L) nativeSendMouseWheel(h, delta, horizontal)
    }

    // --- Native JNI Declarations (strictly 1:1 with velx_jni_bridge.cpp) ---

    private external fun nativeCreateSession(callback: Callback, homeDir: String): Long

    private external fun nativeConnect(
        handle: Long,
        host: String,
        port: Int,
        username: String,
        password: String,
        domain: String,
        width: Int,
        height: Int
    ): Boolean

    private external fun nativeSetSurface(handle: Long, surface: Surface?)
    private external fun nativeDisconnect(handle: Long)
    private external fun nativeDestroySession(handle: Long)

    private external fun nativeSendKeyEvent(
        handle: Long,
        scancode: Int,
        extended: Boolean,
        pressed: Boolean
    )

    private external fun nativeSendUnicodeEvent(handle: Long, codepoint: Int)

    private external fun nativeSendMouseAbsolute(
        handle: Long,
        x: Int,
        y: Int,
        flags: Int
    )

    private external fun nativeSendMouseRelative(
        handle: Long,
        dx: Float,
        dy: Float,
        buttonFlags: Int
    )

    private external fun nativeSendMouseWheel(
        handle: Long,
        delta: Int,
        horizontal: Boolean
    )

    companion object {
        const val STATE_IDLE = 0
        const val STATE_CONNECTING = 1
        const val STATE_CONNECTED = 2
        const val STATE_DISCONNECTED = 3
        const val STATE_ERROR = 4

        // MS-RDPBCGR pointer event flags
        const val PTR_FLAGS_MOVE = 0x0800
        const val PTR_FLAGS_DOWN = 0x8000
        const val PTR_FLAGS_BUTTON1 = 0x1000 // Left mouse button
        const val PTR_FLAGS_BUTTON2 = 0x2000 // Right mouse button
        const val PTR_FLAGS_BUTTON3 = 0x4000 // Middle mouse button

        init {
            System.loadLibrary("velx_rdp")
        }
    }
}
