package id.velx.game.vnc

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.util.Base64
import android.view.Surface
import id.velx.game.model.KeyScancodeCatalog
import id.velx.game.rdp.NativeRdpBridge
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.trunc

/**
 * Lightweight zero-dependency RFB 3.8 client supporting BOTH:
 * - Direct noVNC WebSocket endpoints (ws:// & wss://, RFC 6455 binary subprotocol)
 * - Direct raw VNC TCP endpoints (vnc://host:5900)
 * Renders frames directly to Android Surface with zero artificial FPS throttling.
 */
class VncRfbClient(private val callback: NativeRdpBridge.Callback) {

    private val running = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)

    private var workerThread: Thread? = null
    private var socket: Socket? = null
    private var outStream: DataOutputStream? = null
    private val writeLock = Any()

    private val surfaceLock = Any()
    private var surface: Surface? = null
    private var framebuffer: Bitmap? = null
    private var pixelBuffer: IntArray = IntArray(0)
    private val srcRect = Rect()
    private val dstRect = Rect()

    @Volatile
    private var fbWidth = 1280

    @Volatile
    private var fbHeight = 720

    private var cursorX = 640f
    private var cursorY = 360f
    private var residualDx = 0f
    private var residualDy = 0f
    private var buttonMask = 0

    fun setSurface(newSurface: Surface?) {
        synchronized(surfaceLock) {
            surface = newSurface
        }
        presentFrame()
    }

    fun connectWebSocket(wsUrl: String, password: String) {
        startWorker {
            val uri = Uri.parse(wsUrl)
            val isTls = uri.scheme.equals("wss", ignoreCase = true)
            val host = uri.host ?: throw IllegalArgumentException("Host WebSocket tidak valid")
            val port = if (uri.port in 1..65535) uri.port else if (isTls) 443 else 80
            val path = buildString {
                append(uri.encodedPath?.takeIf { it.isNotEmpty() } ?: "/")
                uri.encodedQuery?.let { append('?').append(it) }
            }
            callback.onStateChanged(NativeRdpBridge.STATE_CONNECTING, "Menghubungkan noVNC-WS $host:$port...")

            val sock = openSocket(host, port, isTls)
            socket = sock
            performWebSocketHandshake(sock, host, port, path)

            val wsIn = WebSocketBinaryInputStream(BufferedInputStream(sock.getInputStream(), 65536))
            val wsOut = WebSocketBinaryOutputStream(sock.getOutputStream())
            runRfbSession(DataInputStream(wsIn), DataOutputStream(wsOut), password)
        }
    }

    fun connectRawTcp(host: String, port: Int, password: String) {
        startWorker {
            callback.onStateChanged(NativeRdpBridge.STATE_CONNECTING, "Menghubungkan VNC $host:$port...")
            val sock = openSocket(host, port, tls = false)
            socket = sock
            runRfbSession(
                DataInputStream(BufferedInputStream(sock.getInputStream(), 65536)),
                DataOutputStream(sock.getOutputStream()),
                password
            )
        }
    }

    fun disconnect() {
        stopRequested.set(true)
        connected.set(false)
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        workerThread?.interrupt()
    }

    fun destroy() {
        disconnect()
        synchronized(surfaceLock) {
            surface = null
            framebuffer?.recycle()
            framebuffer = null
        }
    }

    fun sendKey(scancode: Int, extended: Boolean, pressed: Boolean) {
        if (!connected.get()) return
        val keysym = scancodeToKeysym(scancode, extended) ?: return
        sendKeysym(keysym, pressed)
    }

    fun sendUnicode(codepoint: Int) {
        if (!connected.get() || codepoint <= 0) return
        val keysym = if (codepoint < 0x100) codepoint else (0x01000000 or codepoint)
        sendKeysym(keysym, true)
        sendKeysym(keysym, false)
    }

    fun sendMouseAbsolute(x: Int, y: Int, flags: Int) {
        if (!connected.get()) return
        val cx = x.coerceIn(0, (fbWidth - 1).coerceAtLeast(0))
        val cy = y.coerceIn(0, (fbHeight - 1).coerceAtLeast(0))
        cursorX = cx.toFloat()
        cursorY = cy.toFloat()
        updateButtonMask(flags)
        sendPointerPacket(buttonMask, cx, cy)
    }

    fun sendMouseRelative(dx: Float, dy: Float, buttonFlags: Int) {
        if (!connected.get()) return
        residualDx += dx
        residualDy += dy
        val stepX = trunc(residualDx).toInt()
        val stepY = trunc(residualDy).toInt()
        residualDx -= stepX
        residualDy -= stepY

        val w = fbWidth.toFloat().coerceAtLeast(4f)
        val h = fbHeight.toFloat().coerceAtLeast(4f)
        var nx = cursorX + stepX
        var ny = cursorY + stepY
        val margin = 16f
        if (nx <= margin || nx >= w - margin) nx = (w * 0.5f + stepX).coerceIn(margin, w - margin)
        if (ny <= margin || ny >= h - margin) ny = (h * 0.5f + stepY).coerceIn(margin, h - margin)
        cursorX = nx
        cursorY = ny

        if (buttonFlags != 0) {
            updateButtonMask(buttonFlags)
        }
        sendPointerPacket(buttonMask, cursorX.toInt(), cursorY.toInt())
    }

    fun sendMouseWheel(delta: Int) {
        if (!connected.get() || delta == 0) return
        val wheelBit = if (delta > 0) 8 else 16 // RFB button 4 (up) / 5 (down)
        val cx = cursorX.toInt().coerceIn(0, (fbWidth - 1).coerceAtLeast(0))
        val cy = cursorY.toInt().coerceIn(0, (fbHeight - 1).coerceAtLeast(0))
        sendPointerPacket(buttonMask or wheelBit, cx, cy)
        sendPointerPacket(buttonMask, cx, cy)
    }

    private fun startWorker(block: () -> Unit) {
        if (!running.compareAndSet(false, true)) return
        stopRequested.set(false)
        connected.set(false)
        workerThread = Thread({
            try {
                block()
                if (!stopRequested.get()) {
                    callback.onStateChanged(NativeRdpBridge.STATE_DISCONNECTED, "Koneksi VNC ditutup")
                }
            } catch (e: Exception) {
                if (!stopRequested.get()) {
                    callback.onStateChanged(
                        NativeRdpBridge.STATE_ERROR,
                        e.message?.takeIf { it.isNotBlank() } ?: "Gagal terhubung ke server VNC/noVNC"
                    )
                }
            } finally {
                connected.set(false)
                running.set(false)
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
                socket = null
            }
        }, "VelxVncThread").apply { start() }
    }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun openSocket(host: String, port: Int, tls: Boolean): Socket {
        val raw = Socket()
        raw.tcpNoDelay = true
        raw.keepAlive = true
        raw.connect(InetSocketAddress(host, port), 15000)
        if (!tls) return raw

        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })
        val sslCtx = SSLContext.getInstance("TLS")
        sslCtx.init(null, trustAll, SecureRandom())
        val sslSocket = sslCtx.socketFactory.createSocket(raw, host, port, true)
        sslSocket.tcpNoDelay = true
        return sslSocket
    }

    private fun performWebSocketHandshake(sock: Socket, host: String, port: Int, path: String) {
        val keyBytes = ByteArray(16)
        SecureRandom().nextBytes(keyBytes)
        val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)

        val hostHeader = if (port == 80 || port == 443) host else "$host:$port"
        val req = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(hostHeader).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("Sec-WebSocket-Protocol: binary\r\n\r\n")
        }
        val out = sock.getOutputStream()
        out.write(req.toByteArray(Charsets.ISO_8859_1))
        out.flush()

        val inp = sock.getInputStream()
        val headerBuf = ByteArrayOutputStream()
        var matched = 0
        while (matched < 4) {
            val b = inp.read()
            if (b < 0) throw EOFException("WebSocket handshake terputus")
            headerBuf.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
        }
        val statusLine = headerBuf.toString("ISO-8859-1").lineSequence().firstOrNull().orEmpty()
        if (!statusLine.contains("101")) {
            throw IllegalStateException("Handshake WebSocket ditolak: $statusLine")
        }
    }

    private fun runRfbSession(inp: DataInputStream, out: DataOutputStream, password: String) {
        outStream = out

        // 1. RFB ProtocolVersion handshake
        val verBytes = ByteArray(12)
        inp.readFully(verBytes)
        val serverVer = String(verBytes, Charsets.US_ASCII)
        if (!serverVer.startsWith("RFB ")) {
            throw IllegalStateException("Server bukan protokol RFB/VNC valid")
        }
        val minor = serverVer.substring(8, 11).toIntOrNull() ?: 8
        val clientVer = if (minor >= 8) "RFB 003.008\n" else "RFB 003.003\n"
        synchronized(writeLock) {
            out.write(clientVer.toByteArray(Charsets.US_ASCII))
            out.flush()
        }

        // 2. Security handshake (None=1 or VNC Auth=2)
        val chosenSecType = if (minor >= 7) {
            val count = inp.readUnsignedByte()
            if (count == 0) {
                val reasonLen = inp.readInt()
                val reason = ByteArray(reasonLen.coerceIn(0, 4096)).also { inp.readFully(it) }
                throw IllegalStateException(String(reason, Charsets.UTF_8))
            }
            val types = ByteArray(count).also { inp.readFully(it) }
            val selected = when {
                types.contains(1.toByte()) -> 1
                types.contains(2.toByte()) -> 2
                else -> throw IllegalStateException("Metode autentikasi VNC tidak didukung (hanya None/VNCAuth)")
            }
            synchronized(writeLock) {
                out.writeByte(selected)
                out.flush()
            }
            selected
        } else {
            val secType = inp.readInt()
            if (secType == 0) {
                val len = inp.readInt()
                val msg = ByteArray(len.coerceIn(0, 4096)).also { inp.readFully(it) }
                throw IllegalStateException(String(msg, Charsets.UTF_8))
            }
            secType
        }

        if (chosenSecType == 2) {
            val challenge = ByteArray(16)
            inp.readFully(challenge)
            val response = encryptVncChallenge(challenge, password)
            synchronized(writeLock) {
                out.write(response)
                out.flush()
            }
        }

        if (minor >= 8 || chosenSecType == 2) {
            val authResult = inp.readInt()
            if (authResult != 0) {
                val msg = if (minor >= 8) {
                    val len = inp.readInt().coerceIn(0, 4096)
                    ByteArray(len).also { inp.readFully(it) }.toString(Charsets.UTF_8)
                } else {
                    "Password VNC salah"
                }
                throw IllegalStateException(msg.ifBlank { "Autentikasi VNC gagal" })
            }
        }

        // 3. ClientInit (shared = 1)
        synchronized(writeLock) {
            out.writeByte(1)
            out.flush()
        }

        // 4. ServerInit
        val w = inp.readUnsignedShort()
        val h = inp.readUnsignedShort()
        inp.skipBytes(16) // Server default PixelFormat
        val nameLen = inp.readInt().coerceIn(0, 4096)
        if (nameLen > 0) {
            val nameBuf = ByteArray(nameLen)
            inp.readFully(nameBuf)
        }

        allocateFramebuffer(w, h)
        callback.onDesktopResized(w, h)

        // 5. SetPixelFormat -> 32-bit BGRA/RGBX little-endian matching ARGB_8888 IntArray
        synchronized(writeLock) {
            out.writeByte(0) // SetPixelFormat
            out.write(ByteArray(3)) // padding
            out.writeByte(32) // bits-per-pixel
            out.writeByte(24) // depth
            out.writeByte(0) // big-endian = false
            out.writeByte(1) // true-colour = true
            out.writeShort(255) // red-max
            out.writeShort(255) // green-max
            out.writeShort(255) // blue-max
            out.writeByte(16) // red-shift
            out.writeByte(8) // green-shift
            out.writeByte(0) // blue-shift
            out.write(ByteArray(3)) // padding

            // SetEncodings: Zlib(6), CopyRect(1), Raw(0), DesktopSize(-223)
            out.writeByte(2)
            out.writeByte(0)
            out.writeShort(4)
            out.writeInt(6)
            out.writeInt(1)
            out.writeInt(0)
            out.writeInt(-223)
            out.flush()
        }

        connected.set(true)
        callback.onStateChanged(NativeRdpBridge.STATE_CONNECTED, "Terhubung")

        val zlibInflater = Inflater()
        var rawScratch = ByteArray(65536)
        sendFramebufferUpdateRequest(incremental = false)

        // 6. Uncapped event-driven frame loop
        while (!stopRequested.get()) {
            val msgType = inp.readUnsignedByte()
            when (msgType) {
                0 -> { // FramebufferUpdate
                    inp.readUnsignedByte() // padding
                    val numRects = inp.readUnsignedShort()
                    var resized = false
                    for (r in 0 until numRects) {
                        val rx = inp.readUnsignedShort()
                        val ry = inp.readUnsignedShort()
                        val rw = inp.readUnsignedShort()
                        val rh = inp.readUnsignedShort()
                        val encoding = inp.readInt()

                        when (encoding) {
                            -223 -> { // DesktopSize pseudo-encoding
                                allocateFramebuffer(rw, rh)
                                callback.onDesktopResized(rw, rh)
                                resized = true
                            }
                            0 -> { // Raw
                                val byteCount = rw * rh * 4
                                if (rawScratch.size < byteCount) rawScratch = ByteArray(byteCount)
                                inp.readFully(rawScratch, 0, byteCount)
                                blitRectBgra(rx, ry, rw, rh, rawScratch)
                            }
                            1 -> { // CopyRect
                                val sx = inp.readUnsignedShort()
                                val sy = inp.readUnsignedShort()
                                copyRect(sx, sy, rx, ry, rw, rh)
                            }
                            6 -> { // Zlib
                                val compLen = inp.readInt()
                                val comp = ByteArray(compLen)
                                inp.readFully(comp)
                                val byteCount = rw * rh * 4
                                if (rawScratch.size < byteCount) rawScratch = ByteArray(byteCount)
                                zlibInflater.setInput(comp)
                                var offset = 0
                                while (offset < byteCount && !zlibInflater.needsInput()) {
                                    val n = zlibInflater.inflate(rawScratch, offset, byteCount - offset)
                                    if (n == 0) break
                                    offset += n
                                }
                                blitRectBgra(rx, ry, rw, rh, rawScratch)
                            }
                            else -> throw IllegalStateException("Encoding VNC tidak didukung: $encoding")
                        }
                    }
                    presentFrame()
                    sendFramebufferUpdateRequest(incremental = !resized)
                }
                1 -> { // SetColourMapEntries
                    inp.readUnsignedByte()
                    inp.readUnsignedShort()
                    val nColors = inp.readUnsignedShort()
                    inp.skipBytes(nColors * 6)
                }
                2 -> Unit // Bell
                3 -> { // ServerCutText
                    inp.skipBytes(3)
                    val len = inp.readInt().coerceAtLeast(0)
                    var rem = len
                    while (rem > 0) {
                        val skipped = inp.skipBytes(rem)
                        if (skipped <= 0) break
                        rem -= skipped
                    }
                }
            }
        }
        zlibInflater.end()
    }

    private fun allocateFramebuffer(w: Int, h: Int) {
        val safeW = w.coerceAtLeast(1)
        val safeH = h.coerceAtLeast(1)
        synchronized(surfaceLock) {
            fbWidth = safeW
            fbHeight = safeH
            cursorX = safeW * 0.5f
            cursorY = safeH * 0.5f
            pixelBuffer = IntArray(safeW * safeH)
            framebuffer?.recycle()
            framebuffer = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
            srcRect.set(0, 0, safeW, safeH)
        }
    }

    private fun blitRectBgra(rx: Int, ry: Int, rw: Int, rh: Int, bytes: ByteArray) {
        synchronized(surfaceLock) {
            val w = fbWidth
            val h = fbHeight
            val pixels = pixelBuffer
            var srcIdx = 0
            for (row in 0 until rh) {
                val dy = ry + row
                if (dy !in 0 until h) {
                    srcIdx += rw * 4
                    continue
                }
                val dstRow = dy * w
                for (col in 0 until rw) {
                    val dx = rx + col
                    val b = bytes[srcIdx].toInt() and 0xFF
                    val g = bytes[srcIdx + 1].toInt() and 0xFF
                    val r = bytes[srcIdx + 2].toInt() and 0xFF
                    srcIdx += 4
                    if (dx in 0 until w) {
                        pixels[dstRow + dx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
        }
    }

    private fun copyRect(sx: Int, sy: Int, dx: Int, dy: Int, rw: Int, rh: Int) {
        synchronized(surfaceLock) {
            val w = fbWidth
            val h = fbHeight
            val pixels = pixelBuffer
            val temp = IntArray(rw * rh)
            for (row in 0 until rh) {
                val srcY = sy + row
                if (srcY in 0 until h) {
                    val maxCols = minOf(rw, w - sx).coerceAtLeast(0)
                    if (sx >= 0 && maxCols > 0) {
                        System.arraycopy(pixels, srcY * w + sx, temp, row * rw, maxCols)
                    }
                }
            }
            for (row in 0 until rh) {
                val dstY = dy + row
                if (dstY in 0 until h) {
                    val maxCols = minOf(rw, w - dx).coerceAtLeast(0)
                    if (dx >= 0 && maxCols > 0) {
                        System.arraycopy(temp, row * rw, pixels, dstY * w + dx, maxCols)
                    }
                }
            }
        }
    }

    private fun presentFrame() {
        synchronized(surfaceLock) {
            val s = surface ?: return
            val bmp = framebuffer ?: return
            if (!s.isValid) return
            bmp.setPixels(pixelBuffer, 0, fbWidth, 0, 0, fbWidth, fbHeight)
            val canvas = try {
                s.lockHardwareCanvas()
            } catch (_: Throwable) {
                try {
                    s.lockCanvas(null)
                } catch (_: Throwable) {
                    null
                }
            } ?: return
            try {
                dstRect.set(0, 0, canvas.width, canvas.height)
                canvas.drawBitmap(bmp, srcRect, dstRect, null)
            } finally {
                try {
                    s.unlockCanvasAndPost(canvas)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun sendFramebufferUpdateRequest(incremental: Boolean) {
        val out = outStream ?: return
        synchronized(writeLock) {
            out.writeByte(3)
            out.writeByte(if (incremental) 1 else 0)
            out.writeShort(0)
            out.writeShort(0)
            out.writeShort(fbWidth)
            out.writeShort(fbHeight)
            out.flush()
        }
    }

    private fun sendKeysym(keysym: Int, pressed: Boolean) {
        val out = outStream ?: return
        try {
            synchronized(writeLock) {
                out.writeByte(4)
                out.writeByte(if (pressed) 1 else 0)
                out.writeShort(0)
                out.writeInt(keysym)
                out.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun sendPointerPacket(mask: Int, x: Int, y: Int) {
        val out = outStream ?: return
        try {
            synchronized(writeLock) {
                out.writeByte(5)
                out.writeByte(mask and 0xFF)
                out.writeShort(x.coerceIn(0, 65535))
                out.writeShort(y.coerceIn(0, 65535))
                out.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun updateButtonMask(flags: Int) {
        val isDown = (flags and NativeRdpBridge.PTR_FLAGS_DOWN) != 0
        if ((flags and NativeRdpBridge.PTR_FLAGS_BUTTON1) != 0) {
            buttonMask = if (isDown) buttonMask or 1 else buttonMask and 1.inv()
        }
        if ((flags and NativeRdpBridge.PTR_FLAGS_BUTTON3) != 0) {
            buttonMask = if (isDown) buttonMask or 2 else buttonMask and 2.inv()
        }
        if ((flags and NativeRdpBridge.PTR_FLAGS_BUTTON2) != 0) {
            buttonMask = if (isDown) buttonMask or 4 else buttonMask and 4.inv()
        }
    }

    private fun encryptVncChallenge(challenge: ByteArray, password: String): ByteArray {
        val rawKey = ByteArray(8)
        val pwBytes = password.toByteArray(Charsets.ISO_8859_1)
        for (i in 0 until minOf(8, pwBytes.size)) {
            // VNC DES uses bit-reversed bytes
            var b = pwBytes[i].toInt() and 0xFF
            var rev = 0
            for (bit in 0 until 8) {
                rev = (rev shl 1) or (b and 1)
                b = b ushr 1
            }
            rawKey[i] = rev.toByte()
        }
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(rawKey, "DES"))
        return cipher.doFinal(challenge)
    }

    private fun scancodeToKeysym(scancode: Int, extended: Boolean): Int? {
        if (extended) {
            return when (scancode) {
                KeyScancodeCatalog.SC_UP -> 0xFF52
                KeyScancodeCatalog.SC_DOWN -> 0xFF54
                KeyScancodeCatalog.SC_LEFT -> 0xFF51
                KeyScancodeCatalog.SC_RIGHT -> 0xFF53
                else -> null
            }
        }
        return when (scancode) {
            KeyScancodeCatalog.SC_ESC -> 0xFF1B
            KeyScancodeCatalog.SC_1 -> '1'.code
            KeyScancodeCatalog.SC_2 -> '2'.code
            KeyScancodeCatalog.SC_3 -> '3'.code
            KeyScancodeCatalog.SC_4 -> '4'.code
            KeyScancodeCatalog.SC_5 -> '5'.code
            KeyScancodeCatalog.SC_6 -> '6'.code
            KeyScancodeCatalog.SC_7 -> '7'.code
            KeyScancodeCatalog.SC_8 -> '8'.code
            KeyScancodeCatalog.SC_9 -> '9'.code
            KeyScancodeCatalog.SC_0 -> '0'.code
            KeyScancodeCatalog.SC_BACKSPACE -> 0xFF08
            KeyScancodeCatalog.SC_TAB -> 0xFF09
            KeyScancodeCatalog.SC_ENTER -> 0xFF0D
            KeyScancodeCatalog.SC_LCTRL -> 0xFFE3
            KeyScancodeCatalog.SC_LSHIFT -> 0xFFE1
            KeyScancodeCatalog.SC_LALT -> 0xFFE9
            KeyScancodeCatalog.SC_SPACE -> ' '.code
            KeyScancodeCatalog.SC_SLASH -> '/'.code
            KeyScancodeCatalog.SC_Q -> 'q'.code
            KeyScancodeCatalog.SC_W -> 'w'.code
            KeyScancodeCatalog.SC_E -> 'e'.code
            KeyScancodeCatalog.SC_R -> 'r'.code
            KeyScancodeCatalog.SC_T -> 't'.code
            KeyScancodeCatalog.SC_Y -> 'y'.code
            KeyScancodeCatalog.SC_U -> 'u'.code
            KeyScancodeCatalog.SC_I -> 'i'.code
            KeyScancodeCatalog.SC_O -> 'o'.code
            KeyScancodeCatalog.SC_P -> 'p'.code
            KeyScancodeCatalog.SC_A -> 'a'.code
            KeyScancodeCatalog.SC_S -> 's'.code
            KeyScancodeCatalog.SC_D -> 'd'.code
            KeyScancodeCatalog.SC_F -> 'f'.code
            KeyScancodeCatalog.SC_G -> 'g'.code
            KeyScancodeCatalog.SC_H -> 'h'.code
            KeyScancodeCatalog.SC_J -> 'j'.code
            KeyScancodeCatalog.SC_K -> 'k'.code
            KeyScancodeCatalog.SC_L -> 'l'.code
            KeyScancodeCatalog.SC_Z -> 'z'.code
            KeyScancodeCatalog.SC_X -> 'x'.code
            KeyScancodeCatalog.SC_C -> 'c'.code
            KeyScancodeCatalog.SC_V -> 'v'.code
            KeyScancodeCatalog.SC_B -> 'b'.code
            KeyScancodeCatalog.SC_N -> 'n'.code
            KeyScancodeCatalog.SC_M -> 'm'.code
            KeyScancodeCatalog.SC_F1 -> 0xFFBE
            KeyScancodeCatalog.SC_F2 -> 0xFFBF
            KeyScancodeCatalog.SC_F3 -> 0xFFC0
            KeyScancodeCatalog.SC_F4 -> 0xFFC1
            KeyScancodeCatalog.SC_F5 -> 0xFFC2
            KeyScancodeCatalog.SC_F6 -> 0xFFC3
            KeyScancodeCatalog.SC_F7 -> 0xFFC4
            KeyScancodeCatalog.SC_F8 -> 0xFFC5
            KeyScancodeCatalog.SC_F9 -> 0xFFC6
            KeyScancodeCatalog.SC_F10 -> 0xFFC7
            KeyScancodeCatalog.SC_F11 -> 0xFFC8
            KeyScancodeCatalog.SC_F12 -> 0xFFC9
            else -> null
        }
    }

    /** Minimal RFC 6455 binary frame reader for websockify streams. */
    private class WebSocketBinaryInputStream(private val raw: InputStream) : InputStream() {
        private var currentFrame: ByteArray = ByteArray(0)
        private var pos = 0

        override fun read(): Int {
            val b = ByteArray(1)
            val n = read(b, 0, 1)
            return if (n < 0) -1 else (b[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (pos >= currentFrame.size) {
                if (!readNextFrame()) return -1
            }
            val avail = minOf(len, currentFrame.size - pos)
            System.arraycopy(currentFrame, pos, b, off, avail)
            pos += avail
            return avail
        }

        private fun readNextFrame(): Boolean {
            while (true) {
                val b0 = raw.read()
                if (b0 < 0) return false
                val b1 = raw.read()
                if (b1 < 0) return false

                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var payloadLen = (b1 and 0x7F).toLong()
                if (payloadLen == 126L) {
                    payloadLen = ((readByte() shl 8) or readByte()).toLong()
                } else if (payloadLen == 127L) {
                    payloadLen = 0L
                    for (i in 0 until 8) {
                        payloadLen = (payloadLen shl 8) or readByte().toLong()
                    }
                }
                val maskKey = if (masked) ByteArray(4) { readByte().toByte() } else null
                val data = ByteArray(payloadLen.toInt())
                var readOff = 0
                while (readOff < data.size) {
                    val n = raw.read(data, readOff, data.size - readOff)
                    if (n < 0) return false
                    readOff += n
                }
                if (maskKey != null) {
                    for (i in data.indices) {
                        data[i] = (data[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                    }
                }
                when (opcode) {
                    0x0, 0x1, 0x2 -> {
                        currentFrame = data
                        pos = 0
                        return true
                    }
                    0x8 -> return false // Close
                    0x9, 0xA -> continue // Ping / Pong
                }
            }
        }

        private fun readByte(): Int {
            val v = raw.read()
            if (v < 0) throw EOFException("WebSocket EOF")
            return v
        }
    }

    /** Minimal RFC 6455 client-masked binary frame writer for websockify streams. */
    private class WebSocketBinaryOutputStream(private val raw: OutputStream) : OutputStream() {
        private val rng = SecureRandom()
        private val buffer = ByteArrayOutputStream(256)

        override fun write(b: Int) {
            buffer.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            buffer.write(b, off, len)
        }

        override fun flush() {
            val payload = buffer.toByteArray()
            buffer.reset()
            if (payload.isEmpty()) return

            val header = ByteArrayOutputStream(14)
            header.write(0x82) // FIN + Binary opcode
            val len = payload.size
            when {
                len < 126 -> header.write(0x80 or len)
                len <= 65535 -> {
                    header.write(0x80 or 126)
                    header.write((len ushr 8) and 0xFF)
                    header.write(len and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((len.toLong() ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            val mask = ByteArray(4)
            rng.nextBytes(mask)
            header.write(mask)
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            raw.write(header.toByteArray())
            raw.write(payload)
            raw.flush()
        }
    }
}
