package id.velx.game.vnc

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.view.View
import android.view.ViewTreeObserver
import android.webkit.ConsoleMessage
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import id.velx.game.model.KeyScancodeCatalog
import id.velx.game.rdp.NativeRdpBridge
import kotlin.math.roundToInt

/**
 * Hardware-accelerated Android WebView controller for noVNC HTTP/HTTPS web URLs
 * (supports Cloudflare Tunnel, Proxmox, Docker, Pterodactyl, websockify --web, self-signed HTTPS)
 * with:
 * - Landscape-layout guard so noVNC never initializes in portrait while activity rotates
 * - Automatic remote desktop resize (`resize=remote`) scaled to target gaming resolution (720p/1080p/Native)
 * - Direct JS input bridge from HudOverlayView to the noVNC <canvas>
 */
class NoVncWebController(
    private val webView: WebView,
    private val callback: Callback
) {

    interface Callback {
        fun onConnecting(detail: String)
        fun onReady()
        fun onError(message: String)
    }

    private var activePassword: String = ""
    private var targetCssWidth: Int = 1280
    private var desktopW = 1280
    private var desktopH = 720
    private var isDestroyed = false
    private var loadStarted = false
    private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun connect(rawUrl: String, password: String, preferredWidth: Int = 1280) {
        activePassword = password
        targetCssWidth = preferredWidth.coerceAtLeast(1024)
        loadStarted = false
        val finalUrl = buildNoVncUrl(rawUrl, password)
        callback.onConnecting("Membuka noVNC · $rawUrl")

        webView.setBackgroundColor(Color.parseColor("#09090B"))
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = false
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (isDestroyed) return
                applyViewportScaleForLandscape()
                injectBridgeScript()
                callback.onReady()
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // Gaming mode: auto-accept self-signed HTTPS certs on LAN / VPS noVNC panels
                handler?.proceed()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (isDestroyed) return
                if (request?.isForMainFrame == true) {
                    val desc = error?.description?.toString().orEmpty().ifBlank { "Gagal memuat halaman noVNC" }
                    callback.onError(desc)
                }
            }
        }

        // Wait until the WebView has settled into true landscape (width > height) before loading noVNC,
        // preventing noVNC from requesting a portrait desktop size during portrait->landscape rotation.
        val startLoad = {
            if (!isDestroyed && !loadStarted) {
                loadStarted = true
                removeLayoutListener()
                applyViewportScaleForLandscape()
                webView.loadUrl(finalUrl)
            }
        }

        if (webView.width > webView.height && webView.width > 0) {
            startLoad()
        } else {
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                if (webView.width > webView.height && webView.width > 0) {
                    startLoad()
                }
            }
            layoutListener = listener
            webView.viewTreeObserver.addOnGlobalLayoutListener(listener)
            // Safety fallback in case layout event already fired
            webView.postDelayed({ startLoad() }, 450L)
        }

        // Keep noVNC synced if display cutouts or system bars alter viewport size
        webView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val newW = right - left
            val newH = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if (!isDestroyed && loadStarted && newW > newH && (newW != oldW || newH != oldH)) {
                applyViewportScaleForLandscape()
                webView.evaluateJavascript("window.__velx && window.__velx.forceResize();", null)
            }
        }
    }

    private fun applyViewportScaleForLandscape() {
        val vw = webView.width
        val vh = webView.height
        if (vw <= 0 || vh <= 0 || vw < vh) return

        // Map physical landscape width to desired logical CSS width (e.g. 1280px for 720p, 1920px for 1080p)
        // so Minecraft/Roblox UI renders crisp and fills 100% of the landscape screen with zero sidebars.
        val effectiveTargetW = minOf(targetCssWidth, maxOf(1280, vw))
        val scalePercent = ((vw.toFloat() / effectiveTargetW.toFloat()) * 100f).roundToInt().coerceIn(50, 400)
        webView.setInitialScale(scalePercent)
    }

    private fun removeLayoutListener() {
        val l = layoutListener ?: return
        layoutListener = null
        try {
            if (webView.viewTreeObserver.isAlive) {
                webView.viewTreeObserver.removeOnGlobalLayoutListener(l)
            }
        } catch (_: Throwable) {
        }
    }

    fun setDesktopSize(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            desktopW = w
            desktopH = h
        }
    }

    fun sendKey(scancode: Int, extended: Boolean, pressed: Boolean) {
        if (isDestroyed) return
        val domKey = scancodeToDomKey(scancode, extended) ?: return
        val js = "window.__velx && window.__velx.key('${domKey.key}','${domKey.code}',${domKey.keyCode},${if (pressed) "true" else "false"});"
        webView.post { if (!isDestroyed) webView.evaluateJavascript(js, null) }
    }

    fun sendUnicode(codepoint: Int) {
        if (isDestroyed || codepoint <= 0) return
        val ch = codepoint.toChar()
        val escaped = when (ch) {
            '\\' -> "\\\\"
            '\'' -> "\\'"
            '\n' -> return
            else -> ch.toString()
        }
        val js = "window.__velx && window.__velx.char('$escaped',$codepoint);"
        webView.post { if (!isDestroyed) webView.evaluateJavascript(js, null) }
    }

    fun sendMouseAbsolute(x: Int, y: Int, flags: Int) {
        if (isDestroyed) return
        val nx = (x.toFloat() / desktopW.coerceAtLeast(1)).coerceIn(0f, 1f)
        val ny = (y.toFloat() / desktopH.coerceAtLeast(1)).coerceIn(0f, 1f)
        val js = "window.__velx && window.__velx.mouseAbs($nx,$ny,$flags);"
        webView.post { if (!isDestroyed) webView.evaluateJavascript(js, null) }
    }

    fun sendMouseRelative(dx: Float, dy: Float, buttonFlags: Int) {
        if (isDestroyed) return
        val js = "window.__velx && window.__velx.mouseRel($dx,$dy,$buttonFlags);"
        webView.post { if (!isDestroyed) webView.evaluateJavascript(js, null) }
    }

    fun sendMouseWheel(delta: Int) {
        if (isDestroyed) return
        val js = "window.__velx && window.__velx.wheel($delta);"
        webView.post { if (!isDestroyed) webView.evaluateJavascript(js, null) }
    }

    fun destroy() {
        isDestroyed = true
        removeLayoutListener()
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.destroy()
    }

    private fun buildNoVncUrl(rawUrl: String, password: String): String {
        return try {
            val uri = Uri.parse(rawUrl)
            val path = uri.path.orEmpty().lowercase()
            val isNoVncPage = path.isEmpty() || path == "/" ||
                path.contains("vnc") || path.contains("novnc") ||
                uri.getQueryParameter("path") != null
            if (!isNoVncPage) return rawUrl

            val builder = uri.buildUpon()
            if (uri.getQueryParameter("autoconnect") == null) {
                builder.appendQueryParameter("autoconnect", "1")
            }
            // Prefer resize=remote so Xvnc/TigerVNC dynamically resizes desktop to full landscape
            if (uri.getQueryParameter("resize") == null) {
                builder.appendQueryParameter("resize", "remote")
            }
            if (password.isNotEmpty() && uri.getQueryParameter("password") == null) {
                builder.appendQueryParameter("password", password)
            }
            builder.build().toString()
        } catch (_: Exception) {
            rawUrl
        }
    }

    private fun injectBridgeScript() {
        val escapedPass = activePassword
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "")
        val script = """
            (function(){
              if (window.__velx) {
                window.__velx.forceResize();
                return;
              }
              try {
                var vp = document.querySelector('meta[name="viewport"]');
                if (!vp) {
                  vp = document.createElement('meta');
                  vp.name = 'viewport';
                  document.head && document.head.appendChild(vp);
                }
                vp.content = 'width=$targetCssWidth, user-scalable=no';
              } catch(e){}

              try {
                var st = document.createElement('style');
                st.textContent =
                  '#noVNC_control_bar_anchor,#noVNC_control_bar{display:none!important;}' +
                  'html,body,#noVNC_container,#noVNC_screen{background:#09090B!important;margin:0!important;padding:0!important;width:100vw!important;height:100vh!important;overflow:hidden!important;}' +
                  '#noVNC_screen > div{background:#09090B!important;width:100%!important;height:100%!important;display:flex!important;align-items:center!important;justify-content:center!important;}';
                document.head && document.head.appendChild(st);
              } catch(e){}

              try {
                if (window.localStorage) {
                  window.localStorage.setItem('resize', 'remote');
                }
              } catch(e){}

              var vx = 0.5, vy = 0.5, btnMask = 0;
              var PTR_DOWN = ${NativeRdpBridge.PTR_FLAGS_DOWN};
              var PTR_B1 = ${NativeRdpBridge.PTR_FLAGS_BUTTON1};
              var PTR_B2 = ${NativeRdpBridge.PTR_FLAGS_BUTTON2};
              var PTR_B3 = ${NativeRdpBridge.PTR_FLAGS_BUTTON3};

              function getCanvas(){
                var c = document.querySelector('#noVNC_container canvas, #noVNC_screen canvas, #screen canvas, canvas');
                if (c) return c;
                var frames = document.querySelectorAll('iframe');
                for (var i = 0; i < frames.length; i++) {
                  try {
                    var fc = frames[i].contentDocument && frames[i].contentDocument.querySelector('canvas');
                    if (fc) return fc;
                  } catch(e){}
                }
                return document.body;
              }

              function enforceLandscapeResize(){
                try {
                  var sel = document.getElementById('noVNC_setting_resize');
                  if (sel && sel.value !== 'remote') {
                    sel.value = 'remote';
                    sel.dispatchEvent(new Event('change', { bubbles: true }));
                  }
                  window.dispatchEvent(new Event('resize'));
                } catch(e){}
              }

              var credSubmitted = false;
              function autoSubmitNoVnc(){
                try {
                  var pass = '$escapedPass';
                  var credDlg = document.getElementById('noVNC_credentials_dlg');
                  var connDlg = document.getElementById('noVNC_connect_dlg');
                  var isCredOpen = !!(credDlg && credDlg.classList && credDlg.classList.contains('noVNC_open'));
                  var isConnOpen = !!(connDlg && connDlg.classList && connDlg.classList.contains('noVNC_open'));

                  if (isCredOpen && pass && !credSubmitted) {
                    var pIn = document.getElementById('noVNC_password_input');
                    var pBtn = document.getElementById('noVNC_credentials_button');
                    if (pIn && pBtn) {
                      credSubmitted = true;
                      pIn.value = pass;
                      pBtn.click();
                    }
                    return;
                  }
                  if (isConnOpen && !isCredOpen) {
                    var cBtn = document.getElementById('noVNC_connect_button');
                    if (cBtn) cBtn.click();
                  }
                } catch(e){}
              }

              setTimeout(autoSubmitNoVnc, 600);
              setTimeout(autoSubmitNoVnc, 1600);
              setTimeout(autoSubmitNoVnc, 3000);

              setTimeout(enforceLandscapeResize, 500);
              setTimeout(enforceLandscapeResize, 1500);
              setTimeout(enforceLandscapeResize, 3000);

              function fireMouse(el, type, cx, cy, button, buttons, dx, dy){
                var evt = new MouseEvent(type, {
                  bubbles: true, cancelable: true, view: window,
                  clientX: cx, clientY: cy, screenX: cx, screenY: cy,
                  button: button, buttons: buttons
                });
                try {
                  Object.defineProperty(evt, 'movementX', { value: dx || 0 });
                  Object.defineProperty(evt, 'movementY', { value: dy || 0 });
                } catch(e){}
                el.dispatchEvent(evt);
              }

              function applyButtons(el, cx, cy, flags){
                var isDown = (flags & PTR_DOWN) !== 0;
                var check = [
                  [PTR_B1, 0, 1],
                  [PTR_B2, 2, 2],
                  [PTR_B3, 1, 4]
                ];
                for (var i = 0; i < check.length; i++) {
                  if ((flags & check[i][0]) !== 0) {
                    if (isDown) {
                      btnMask |= check[i][2];
                      fireMouse(el, 'mousedown', cx, cy, check[i][1], btnMask, 0, 0);
                    } else {
                      btnMask &= ~check[i][2];
                      fireMouse(el, 'mouseup', cx, cy, check[i][1], btnMask, 0, 0);
                    }
                  }
                }
              }

              window.__velx = {
                forceResize: enforceLandscapeResize,
                key: function(key, code, keyCode, pressed){
                  var el = getCanvas();
                  if (el && el.focus) el.focus();
                  var type = pressed ? 'keydown' : 'keyup';
                  var ev = new KeyboardEvent(type, {
                    key: key, code: code, keyCode: keyCode, which: keyCode,
                    bubbles: true, cancelable: true
                  });
                  (el || window).dispatchEvent(ev);
                },
                char: function(ch, cp){
                  var el = getCanvas();
                  if (el && el.focus) el.focus();
                  var d = new KeyboardEvent('keydown', { key: ch, keyCode: cp, which: cp, bubbles: true, cancelable: true });
                  var u = new KeyboardEvent('keyup', { key: ch, keyCode: cp, which: cp, bubbles: true, cancelable: true });
                  (el || window).dispatchEvent(d);
                  (el || window).dispatchEvent(u);
                },
                mouseAbs: function(nx, ny, flags){
                  var el = getCanvas();
                  var r = el.getBoundingClientRect ? el.getBoundingClientRect() : {left:0,top:0,width:window.innerWidth,height:window.innerHeight};
                  vx = nx; vy = ny;
                  var cx = r.left + nx * r.width;
                  var cy = r.top + ny * r.height;
                  fireMouse(el, 'mousemove', cx, cy, 0, btnMask, 0, 0);
                  applyButtons(el, cx, cy, flags);
                },
                mouseRel: function(dx, dy, flags){
                  var el = getCanvas();
                  var r = el.getBoundingClientRect ? el.getBoundingClientRect() : {left:0,top:0,width:window.innerWidth,height:window.innerHeight};
                  var w = Math.max(1, r.width), h = Math.max(1, r.height);
                  vx = vx + (dx / w);
                  vy = vy + (dy / h);
                  if (vx < 0.04 || vx > 0.96) vx = 0.5;
                  if (vy < 0.04 || vy > 0.96) vy = 0.5;
                  var cx = r.left + vx * w;
                  var cy = r.top + vy * h;
                  if (dx !== 0 || dy !== 0) {
                    fireMouse(el, 'mousemove', cx, cy, 0, btnMask, dx, dy);
                  }
                  if (flags !== 0) {
                    applyButtons(el, cx, cy, flags);
                  }
                },
                wheel: function(delta){
                  var el = getCanvas();
                  var r = el.getBoundingClientRect ? el.getBoundingClientRect() : {left:0,top:0,width:window.innerWidth,height:window.innerHeight};
                  var ev = new WheelEvent('wheel', {
                    bubbles: true, cancelable: true,
                    clientX: r.left + vx * r.width,
                    clientY: r.top + vy * r.height,
                    deltaY: -delta
                  });
                  el.dispatchEvent(ev);
                }
              };
            })();
        """.trimIndent()
        webView.evaluateJavascript(script, null)
    }

    private data class DomKeyInfo(val key: String, val code: String, val keyCode: Int)

    private fun scancodeToDomKey(scancode: Int, extended: Boolean): DomKeyInfo? {
        if (extended) {
            return when (scancode) {
                KeyScancodeCatalog.SC_UP -> DomKeyInfo("ArrowUp", "ArrowUp", 38)
                KeyScancodeCatalog.SC_DOWN -> DomKeyInfo("ArrowDown", "ArrowDown", 40)
                KeyScancodeCatalog.SC_LEFT -> DomKeyInfo("ArrowLeft", "ArrowLeft", 37)
                KeyScancodeCatalog.SC_RIGHT -> DomKeyInfo("ArrowRight", "ArrowRight", 39)
                else -> null
            }
        }
        return when (scancode) {
            KeyScancodeCatalog.SC_ESC -> DomKeyInfo("Escape", "Escape", 27)
            KeyScancodeCatalog.SC_1 -> DomKeyInfo("1", "Digit1", 49)
            KeyScancodeCatalog.SC_2 -> DomKeyInfo("2", "Digit2", 50)
            KeyScancodeCatalog.SC_3 -> DomKeyInfo("3", "Digit3", 51)
            KeyScancodeCatalog.SC_4 -> DomKeyInfo("4", "Digit4", 52)
            KeyScancodeCatalog.SC_5 -> DomKeyInfo("5", "Digit5", 53)
            KeyScancodeCatalog.SC_6 -> DomKeyInfo("6", "Digit6", 54)
            KeyScancodeCatalog.SC_7 -> DomKeyInfo("7", "Digit7", 55)
            KeyScancodeCatalog.SC_8 -> DomKeyInfo("8", "Digit8", 56)
            KeyScancodeCatalog.SC_9 -> DomKeyInfo("9", "Digit9", 57)
            KeyScancodeCatalog.SC_0 -> DomKeyInfo("0", "Digit0", 48)
            KeyScancodeCatalog.SC_BACKSPACE -> DomKeyInfo("Backspace", "Backspace", 8)
            KeyScancodeCatalog.SC_TAB -> DomKeyInfo("Tab", "Tab", 9)
            KeyScancodeCatalog.SC_ENTER -> DomKeyInfo("Enter", "Enter", 13)
            KeyScancodeCatalog.SC_LCTRL -> DomKeyInfo("Control", "ControlLeft", 17)
            KeyScancodeCatalog.SC_LSHIFT -> DomKeyInfo("Shift", "ShiftLeft", 16)
            KeyScancodeCatalog.SC_LALT -> DomKeyInfo("Alt", "AltLeft", 18)
            KeyScancodeCatalog.SC_SPACE -> DomKeyInfo(" ", "Space", 32)
            KeyScancodeCatalog.SC_SLASH -> DomKeyInfo("/", "Slash", 191)
            KeyScancodeCatalog.SC_Q -> DomKeyInfo("q", "KeyQ", 81)
            KeyScancodeCatalog.SC_W -> DomKeyInfo("w", "KeyW", 87)
            KeyScancodeCatalog.SC_E -> DomKeyInfo("e", "KeyE", 69)
            KeyScancodeCatalog.SC_R -> DomKeyInfo("r", "KeyR", 82)
            KeyScancodeCatalog.SC_T -> DomKeyInfo("t", "KeyT", 84)
            KeyScancodeCatalog.SC_Y -> DomKeyInfo("y", "KeyY", 89)
            KeyScancodeCatalog.SC_U -> DomKeyInfo("u", "KeyU", 85)
            KeyScancodeCatalog.SC_I -> DomKeyInfo("i", "KeyI", 73)
            KeyScancodeCatalog.SC_O -> DomKeyInfo("o", "KeyO", 79)
            KeyScancodeCatalog.SC_P -> DomKeyInfo("p", "KeyP", 80)
            KeyScancodeCatalog.SC_A -> DomKeyInfo("a", "KeyA", 65)
            KeyScancodeCatalog.SC_S -> DomKeyInfo("s", "KeyS", 83)
            KeyScancodeCatalog.SC_D -> DomKeyInfo("d", "KeyD", 68)
            KeyScancodeCatalog.SC_F -> DomKeyInfo("f", "KeyF", 70)
            KeyScancodeCatalog.SC_G -> DomKeyInfo("g", "KeyG", 71)
            KeyScancodeCatalog.SC_H -> DomKeyInfo("h", "KeyH", 72)
            KeyScancodeCatalog.SC_J -> DomKeyInfo("j", "KeyJ", 74)
            KeyScancodeCatalog.SC_K -> DomKeyInfo("k", "KeyK", 75)
            KeyScancodeCatalog.SC_L -> DomKeyInfo("l", "KeyL", 76)
            KeyScancodeCatalog.SC_Z -> DomKeyInfo("z", "KeyZ", 90)
            KeyScancodeCatalog.SC_X -> DomKeyInfo("x", "KeyX", 88)
            KeyScancodeCatalog.SC_C -> DomKeyInfo("c", "KeyC", 67)
            KeyScancodeCatalog.SC_V -> DomKeyInfo("v", "KeyV", 86)
            KeyScancodeCatalog.SC_B -> DomKeyInfo("b", "KeyB", 66)
            KeyScancodeCatalog.SC_N -> DomKeyInfo("n", "KeyN", 78)
            KeyScancodeCatalog.SC_M -> DomKeyInfo("m", "KeyM", 77)
            KeyScancodeCatalog.SC_F1 -> DomKeyInfo("F1", "F1", 112)
            KeyScancodeCatalog.SC_F2 -> DomKeyInfo("F2", "F2", 113)
            KeyScancodeCatalog.SC_F3 -> DomKeyInfo("F3", "F3", 114)
            KeyScancodeCatalog.SC_F4 -> DomKeyInfo("F4", "F4", 115)
            KeyScancodeCatalog.SC_F5 -> DomKeyInfo("F5", "F5", 116)
            KeyScancodeCatalog.SC_F6 -> DomKeyInfo("F6", "F6", 117)
            KeyScancodeCatalog.SC_F7 -> DomKeyInfo("F7", "F7", 118)
            KeyScancodeCatalog.SC_F8 -> DomKeyInfo("F8", "F8", 119)
            KeyScancodeCatalog.SC_F9 -> DomKeyInfo("F9", "F9", 120)
            KeyScancodeCatalog.SC_F10 -> DomKeyInfo("F10", "F10", 121)
            KeyScancodeCatalog.SC_F11 -> DomKeyInfo("F11", "F11", 122)
            KeyScancodeCatalog.SC_F12 -> DomKeyInfo("F12", "F12", 123)
            else -> null
        }
    }
}
