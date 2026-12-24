package id.velx.game.ui.session

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Display
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import id.velx.game.R
import id.velx.game.data.LocalStore
import id.velx.game.model.ControlType
import id.velx.game.model.GamePreset
import id.velx.game.model.HostPortParser
import id.velx.game.model.HudControl
import id.velx.game.model.KeyScancodeCatalog
import id.velx.game.model.LookMode
import id.velx.game.model.ResolutionOption
import id.velx.game.model.ResolvedProtocol
import id.velx.game.model.SensitivityConfig
import id.velx.game.model.TriggerMode
import id.velx.game.rdp.NativeRdpBridge
import id.velx.game.ui.hud.HudOverlayView
import id.velx.game.vnc.NoVncWebController
import id.velx.game.vnc.VncRfbClient
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Screen 2 — Fullscreen Landscape Immersive Gaming Session.
 * Supports:
 * - Native FreeRDP 3.x (3-tier compatibility: Gaming UDP/H.264 -> TCP/TLS -> Legacy RDP)
 * - noVNC Web URLs (WebView + direct JS Canvas input bridge + optional Web touch pass-through)
 * - Direct noVNC WebSocket (ws:// / wss://) and Raw VNC (vnc://) via pure-Kotlin RFB 3.8 client
 */
class GameSessionActivity : AppCompatActivity(), SurfaceHolder.Callback, NativeRdpBridge.Callback {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var store: LocalStore

    // Protocol backends (only one is instantiated per session for minimum memory footprint)
    private var rdpBridge: NativeRdpBridge? = null
    private var noVncWebController: NoVncWebController? = null
    private var vncRfbClient: VncRfbClient? = null

    // Session parameters
    private var protocol: ResolvedProtocol = ResolvedProtocol.RDP
    private var fullUrl: String = ""
    private var host: String = ""
    private var port: Int = HostPortParser.DEFAULT_RDP_PORT
    private var username: String = ""
    private var password: String = ""
    private var activePreset: GamePreset = GamePreset.MINECRAFT
    private var resolutionOption: ResolutionOption = ResolutionOption.HD_720P
    private var sensitivityConfig: SensitivityConfig = SensitivityConfig()
    private var maxRefreshRateHz: Float = 60f
    private var webDirectTouchEnabled: Boolean = false

    // Views
    private lateinit var rdpSurfaceView: SurfaceView
    private lateinit var noVncWebView: WebView
    private lateinit var hudOverlayView: HudOverlayView
    private lateinit var etKeyboardProxy: EditText

    private lateinit var btnQuickMenuTrigger: TextView
    private lateinit var panelQuickMenu: View
    private lateinit var tvQuickMenuHeader: TextView
    private lateinit var btnMenuSwitchPreset: Button
    private lateinit var btnMenuWebTouch: Button

    private lateinit var panelSensitivity: View
    private lateinit var btnModeFreeLook: TextView
    private lateinit var btnModeRobloxRmb: TextView
    private lateinit var btnModeCursor: TextView
    private lateinit var cbSyncSensXY: CheckBox
    private lateinit var sbSensX: SeekBar
    private lateinit var sbSensY: SeekBar
    private lateinit var tvSensXVal: TextView
    private lateinit var tvSensYVal: TextView
    private lateinit var rowSensYLabel: View

    private lateinit var panelHudEditor: View
    private lateinit var tvHudSelectedLabel: TextView
    private lateinit var sbHudSize: SeekBar
    private lateinit var sbHudItemOpacity: SeekBar
    private lateinit var sbHudGlobalOpacity: SeekBar
    private lateinit var btnHudDelete: Button

    private lateinit var panelConnectionOverlay: View
    private lateinit var tvConnectionStateTitle: TextView
    private lateinit var tvConnectionStateDetail: TextView
    private lateinit var btnCancelConnect: Button

    private var updatingSliderProgrammatically = false
    private var updatingKeyboardProxy = false
    private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyMaxRefreshRateMode()
        setContentView(R.layout.activity_game_session)
        applyImmersiveFullscreen()

        store = LocalStore(this)
        parseIntentExtras()
        bindViews()
        setupBackend()
        setupHudAndInput()
        setupQuickMenu()
        setupSensitivityPanel()
        setupHudEditorPanel()
        setupKeyboardProxy()

        loadPresetConfiguration(activePreset)
        startSessionConnection()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
        }
    }

    override fun onDestroy() {
        destroyed = true
        hudOverlayView.releaseAllInputs()
        rdpBridge?.let {
            it.setSurface(null)
            it.disconnect()
            it.destroy()
        }
        rdpBridge = null

        vncRfbClient?.let {
            it.setSurface(null)
            it.destroy()
        }
        vncRfbClient = null

        noVncWebController?.destroy()
        noVncWebController = null

        super.onDestroy()
    }

    private fun parseIntentExtras() {
        protocol = ResolvedProtocol.fromId(intent.getStringExtra(EXTRA_PROTOCOL))
        fullUrl = intent.getStringExtra(EXTRA_FULL_URL).orEmpty()
        host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        port = intent.getIntExtra(EXTRA_PORT, HostPortParser.DEFAULT_RDP_PORT)
        username = intent.getStringExtra(EXTRA_USERNAME).orEmpty()
        password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
        activePreset = GamePreset.fromId(intent.getStringExtra(EXTRA_PRESET))
        resolutionOption = ResolutionOption.fromId(intent.getStringExtra(EXTRA_RESOLUTION))
    }

    private fun bindViews() {
        rdpSurfaceView = findViewById(R.id.rdpSurfaceView)
        noVncWebView = findViewById(R.id.noVncWebView)
        hudOverlayView = findViewById(R.id.hudOverlayView)
        etKeyboardProxy = findViewById(R.id.etKeyboardProxy)

        btnQuickMenuTrigger = findViewById(R.id.btnQuickMenuTrigger)
        panelQuickMenu = findViewById(R.id.panelQuickMenu)
        tvQuickMenuHeader = findViewById(R.id.tvQuickMenuHeader)
        btnMenuSwitchPreset = findViewById(R.id.btnMenuSwitchPreset)
        btnMenuWebTouch = findViewById(R.id.btnMenuWebTouch)

        panelSensitivity = findViewById(R.id.panelSensitivity)
        btnModeFreeLook = findViewById(R.id.btnModeFreeLook)
        btnModeRobloxRmb = findViewById(R.id.btnModeRobloxRmb)
        btnModeCursor = findViewById(R.id.btnModeCursor)
        cbSyncSensXY = findViewById(R.id.cbSyncSensXY)
        sbSensX = findViewById(R.id.sbSensX)
        sbSensY = findViewById(R.id.sbSensY)
        tvSensXVal = findViewById(R.id.tvSensXVal)
        tvSensYVal = findViewById(R.id.tvSensYVal)
        rowSensYLabel = findViewById(R.id.rowSensYLabel)

        panelHudEditor = findViewById(R.id.panelHudEditor)
        tvHudSelectedLabel = findViewById(R.id.tvHudSelectedLabel)
        sbHudSize = findViewById(R.id.sbHudSize)
        sbHudItemOpacity = findViewById(R.id.sbHudItemOpacity)
        sbHudGlobalOpacity = findViewById(R.id.sbHudGlobalOpacity)
        btnHudDelete = findViewById(R.id.btnHudDelete)

        panelConnectionOverlay = findViewById(R.id.panelConnectionOverlay)
        tvConnectionStateTitle = findViewById(R.id.tvConnectionStateTitle)
        tvConnectionStateDetail = findViewById(R.id.tvConnectionStateDetail)
        btnCancelConnect = findViewById(R.id.btnCancelConnect)
    }

    /**
     * Forces the Android display window to lock to the highest refresh rate mode supported
     * by the device hardware (60/90/120/144Hz).
     */
    private fun applyMaxRefreshRateMode() {
        val activeDisplay: Display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return

        val currentMode = activeDisplay.mode
        val bestMode = activeDisplay.supportedModes
            .filter {
                it.physicalWidth == currentMode.physicalWidth &&
                    it.physicalHeight == currentMode.physicalHeight
            }
            .maxByOrNull { it.refreshRate }
            ?: activeDisplay.supportedModes.maxByOrNull { it.refreshRate }

        if (bestMode != null) {
            maxRefreshRateHz = bestMode.refreshRate
            val lp = window.attributes
            lp.preferredDisplayModeId = bestMode.modeId
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lp.preferredRefreshRate = bestMode.refreshRate
            }
            window.attributes = lp
        } else {
            maxRefreshRateHz = activeDisplay.refreshRate
        }
    }

    private fun applySurfaceFrameRate(surface: Surface) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            surface.setFrameRate(
                maxRefreshRateHz,
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                Surface.CHANGE_FRAME_RATE_ALWAYS
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            surface.setFrameRate(
                maxRefreshRateHz,
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
            )
        }
    }

    private fun applyImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun setupBackend() {
        when (protocol) {
            ResolvedProtocol.RDP -> {
                rdpSurfaceView.visibility = View.VISIBLE
                noVncWebView.visibility = View.GONE
                val homeDir = filesDir.absolutePath
                try {
                    android.system.Os.setenv("HOME", homeDir, true)
                    android.system.Os.setenv("XDG_CONFIG_HOME", homeDir, true)
                    android.system.Os.setenv("XDG_CACHE_HOME", cacheDir.absolutePath, true)
                    android.system.Os.setenv("TMPDIR", cacheDir.absolutePath, true)
                } catch (_: Throwable) {
                }
                rdpBridge = NativeRdpBridge(this, homeDir)
                rdpSurfaceView.holder.addCallback(this)
            }
            ResolvedProtocol.NOVNC_WS, ResolvedProtocol.VNC_RAW -> {
                rdpSurfaceView.visibility = View.VISIBLE
                noVncWebView.visibility = View.GONE
                vncRfbClient = VncRfbClient(this)
                rdpSurfaceView.holder.addCallback(this)
            }
            ResolvedProtocol.NOVNC_WEB -> {
                rdpSurfaceView.visibility = View.GONE
                noVncWebView.visibility = View.VISIBLE
                btnMenuWebTouch.visibility = View.VISIBLE
                noVncWebController = NoVncWebController(noVncWebView, object : NoVncWebController.Callback {
                    override fun onConnecting(detail: String) {
                        onStateChanged(NativeRdpBridge.STATE_CONNECTING, detail)
                    }

                    override fun onReady() {
                        onStateChanged(NativeRdpBridge.STATE_CONNECTED, "Terhubung")
                    }

                    override fun onError(message: String) {
                        onStateChanged(NativeRdpBridge.STATE_ERROR, message)
                    }
                })
            }
        }
    }

    private fun dispatchKey(scancode: Int, extended: Boolean, pressed: Boolean) {
        rdpBridge?.sendKey(scancode, extended, pressed)
        vncRfbClient?.sendKey(scancode, extended, pressed)
        noVncWebController?.sendKey(scancode, extended, pressed)
    }

    private fun dispatchUnicode(codepoint: Int) {
        rdpBridge?.sendUnicode(codepoint)
        vncRfbClient?.sendUnicode(codepoint)
        noVncWebController?.sendUnicode(codepoint)
    }

    private fun dispatchMouseAbsolute(x: Int, y: Int, flags: Int) {
        rdpBridge?.sendMouseAbsolute(x, y, flags)
        vncRfbClient?.sendMouseAbsolute(x, y, flags)
        noVncWebController?.sendMouseAbsolute(x, y, flags)
    }

    private fun dispatchMouseRelative(dx: Float, dy: Float, buttonFlags: Int) {
        rdpBridge?.sendMouseRelative(dx, dy, buttonFlags)
        vncRfbClient?.sendMouseRelative(dx, dy, buttonFlags)
        noVncWebController?.sendMouseRelative(dx, dy, buttonFlags)
    }

    private fun dispatchMouseWheel(delta: Int) {
        rdpBridge?.sendMouseWheel(delta, horizontal = false)
        vncRfbClient?.sendMouseWheel(delta)
        noVncWebController?.sendMouseWheel(delta)
    }

    private fun setupHudAndInput() {
        hudOverlayView.inputListener = object : HudOverlayView.InputListener {
            override fun onKeyEvent(scancode: Int, extended: Boolean, pressed: Boolean) {
                dispatchKey(scancode, extended, pressed)
            }

            override fun onMouseAbsolute(x: Int, y: Int, flags: Int) {
                dispatchMouseAbsolute(x, y, flags)
            }

            override fun onMouseRelative(dx: Float, dy: Float, buttonFlags: Int) {
                dispatchMouseRelative(dx, dy, buttonFlags)
            }

            override fun onMouseWheel(delta: Int) {
                dispatchMouseWheel(delta)
            }
        }

        hudOverlayView.editorListener = object : HudOverlayView.EditorListener {
            override fun onControlSelected(control: HudControl?) {
                syncEditorSliders(control)
            }
        }
    }

    private fun setupQuickMenu() {
        tvQuickMenuHeader.text = "[${protocol.badge}] $host:$port · ${maxRefreshRateHz.roundToInt()}Hz"

        btnQuickMenuTrigger.setOnClickListener {
            if (hudOverlayView.editMode) return@setOnClickListener
            val show = panelQuickMenu.visibility != View.VISIBLE
            panelSensitivity.visibility = View.GONE
            panelQuickMenu.visibility = if (show) View.VISIBLE else View.GONE
        }

        findViewById<View>(R.id.btnCloseQuickMenu).setOnClickListener {
            panelQuickMenu.visibility = View.GONE
        }

        findViewById<View>(R.id.btnMenuSensitivity).setOnClickListener {
            panelQuickMenu.visibility = View.GONE
            panelSensitivity.visibility = View.VISIBLE
            syncSensitivityUi()
        }

        findViewById<View>(R.id.btnMenuEditHud).setOnClickListener {
            panelQuickMenu.visibility = View.GONE
            panelSensitivity.visibility = View.GONE
            if (webDirectTouchEnabled) {
                setWebDirectTouch(false)
            }
            enterHudEditor()
        }

        findViewById<View>(R.id.btnMenuAddButton).setOnClickListener {
            panelQuickMenu.visibility = View.GONE
            if (webDirectTouchEnabled) {
                setWebDirectTouch(false)
            }
            showAddButtonDialog()
        }

        btnMenuSwitchPreset.setOnClickListener {
            val next = if (activePreset == GamePreset.MINECRAFT) GamePreset.ROBLOX else GamePreset.MINECRAFT
            loadPresetConfiguration(next)
            panelQuickMenu.visibility = View.GONE
        }

        btnMenuWebTouch.setOnClickListener {
            setWebDirectTouch(!webDirectTouchEnabled)
            panelQuickMenu.visibility = View.GONE
        }

        findViewById<View>(R.id.btnMenuKeyboard).setOnClickListener {
            panelQuickMenu.visibility = View.GONE
            toggleSoftKeyboard()
        }

        findViewById<View>(R.id.btnMenuDisconnect).setOnClickListener {
            disconnectAndFinish()
        }

        btnCancelConnect.setOnClickListener {
            disconnectAndFinish()
        }
    }

    private fun setWebDirectTouch(enabled: Boolean) {
        webDirectTouchEnabled = enabled
        hudOverlayView.releaseAllInputs()
        hudOverlayView.visibility = if (enabled) View.GONE else View.VISIBLE
        btnMenuWebTouch.text = getString(
            if (enabled) R.string.menu_web_touch_off else R.string.menu_web_touch_on
        )
        btnQuickMenuTrigger.text = if (enabled) {
            "MENU · WEB"
        } else {
            "MENU · ${activePreset.shortLabel}"
        }
    }

    private fun setupSensitivityPanel() {
        findViewById<View>(R.id.btnCloseSensitivity).setOnClickListener {
            panelSensitivity.visibility = View.GONE
        }

        btnModeFreeLook.setOnClickListener { updateLookMode(LookMode.FREE_LOOK) }
        btnModeRobloxRmb.setOnClickListener { updateLookMode(LookMode.ROBLOX_RMB_LOOK) }
        btnModeCursor.setOnClickListener { updateLookMode(LookMode.CURSOR_MODE) }

        cbSyncSensXY.setOnCheckedChangeListener { _, checked ->
            if (updatingSliderProgrammatically) return@setOnCheckedChangeListener
            sensitivityConfig = if (checked) {
                sensitivityConfig.copy(linked = true, sensY = sensitivityConfig.sensX)
            } else {
                sensitivityConfig.copy(linked = false)
            }
            applyAndSaveSensitivity()
            syncSensitivityUi()
        }

        sbSensX.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingSliderProgrammatically) return
                val value = progressToSens(progress)
                sensitivityConfig = if (sensitivityConfig.linked) {
                    sensitivityConfig.copy(sensX = value, sensY = value)
                } else {
                    sensitivityConfig.copy(sensX = value)
                }
                applyAndSaveSensitivity()
                syncSensitivityUi()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        sbSensY.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingSliderProgrammatically) return
                val value = progressToSens(progress)
                sensitivityConfig = sensitivityConfig.copy(sensY = value)
                applyAndSaveSensitivity()
                syncSensitivityUi()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun updateLookMode(mode: LookMode) {
        sensitivityConfig = sensitivityConfig.copy(lookMode = mode)
        applyAndSaveSensitivity()
        syncSensitivityUi()
    }

    private fun applyAndSaveSensitivity() {
        hudOverlayView.setSensitivityConfig(sensitivityConfig)
        store.saveSensitivity(activePreset, sensitivityConfig)
    }

    private fun syncSensitivityUi() {
        updatingSliderProgrammatically = true
        applySegmentStyle(btnModeFreeLook, sensitivityConfig.lookMode == LookMode.FREE_LOOK)
        applySegmentStyle(btnModeRobloxRmb, sensitivityConfig.lookMode == LookMode.ROBLOX_RMB_LOOK)
        applySegmentStyle(btnModeCursor, sensitivityConfig.lookMode == LookMode.CURSOR_MODE)

        cbSyncSensXY.isChecked = sensitivityConfig.linked
        sbSensX.progress = sensToProgress(sensitivityConfig.sensX)
        sbSensY.progress = sensToProgress(sensitivityConfig.sensY)
        tvSensXVal.text = String.format(Locale.US, "%.1fx", sensitivityConfig.sensX)
        tvSensYVal.text = String.format(Locale.US, "%.1fx", sensitivityConfig.sensY)

        val yVisibility = if (sensitivityConfig.linked) View.GONE else View.VISIBLE
        rowSensYLabel.visibility = yVisibility
        sbSensY.visibility = yVisibility
        updatingSliderProgrammatically = false
    }

    private fun progressToSens(progress: Int): Float = ((progress + 1) / 10f).coerceIn(0.1f, 5.0f)
    private fun sensToProgress(sens: Float): Int = ((sens * 10f).roundToInt() - 1).coerceIn(0, 49)

    private fun setupHudEditorPanel() {
        findViewById<View>(R.id.btnHudAdd).setOnClickListener {
            showAddButtonDialog()
        }

        btnHudDelete.setOnClickListener {
            hudOverlayView.deleteSelectedControl()
            syncEditorSliders(null)
        }

        findViewById<View>(R.id.btnHudReset).setOnClickListener {
            val defaultLayout = store.resetHudLayout(activePreset)
            hudOverlayView.setLayoutConfig(defaultLayout)
            syncEditorSliders(null)
        }

        findViewById<View>(R.id.btnHudSave).setOnClickListener {
            val saved = hudOverlayView.exportLayoutConfig(activePreset)
            store.saveHudLayout(saved)
            exitHudEditor()
        }

        sbHudSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingSliderProgrammatically) return
                hudOverlayView.updateSelectedSize(28f + progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        sbHudItemOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingSliderProgrammatically) return
                hudOverlayView.updateSelectedOpacity((15 + progress) / 100f)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        sbHudGlobalOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || updatingSliderProgrammatically) return
                hudOverlayView.updateGlobalOpacity((15 + progress) / 100f)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun enterHudEditor() {
        hudOverlayView.editMode = true
        btnQuickMenuTrigger.visibility = View.GONE
        panelHudEditor.visibility = View.VISIBLE
        syncEditorSliders(hudOverlayView.getSelectedControl())
    }

    private fun exitHudEditor() {
        hudOverlayView.editMode = false
        panelHudEditor.visibility = View.GONE
        btnQuickMenuTrigger.visibility = View.VISIBLE
        applyImmersiveFullscreen()
    }

    private fun syncEditorSliders(selected: HudControl?) {
        updatingSliderProgrammatically = true
        sbHudGlobalOpacity.progress = ((hudOverlayView.getGlobalOpacity() * 100f).roundToInt() - 15).coerceIn(0, 85)

        if (selected == null) {
            tvHudSelectedLabel.text = getString(R.string.hud_editor_hint)
            sbHudSize.isEnabled = false
            sbHudItemOpacity.isEnabled = false
            btnHudDelete.isEnabled = false
            btnHudDelete.alpha = 0.4f
        } else {
            tvHudSelectedLabel.text = "[${selected.label}] ${selected.sizeDp.roundToInt()}dp"
            sbHudSize.isEnabled = true
            sbHudItemOpacity.isEnabled = true
            btnHudDelete.isEnabled = true
            btnHudDelete.alpha = 1.0f
            sbHudSize.progress = (selected.sizeDp.roundToInt() - 28).coerceIn(0, 132)
            sbHudItemOpacity.progress = ((selected.opacity * 100f).roundToInt() - 15).coerceIn(0, 85)
        }
        updatingSliderProgrammatically = false
    }

    private fun showAddButtonDialog() {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_add_button, null)
        val spAction = dialogView.findViewById<Spinner>(R.id.spActionMapping)
        val etLabel = dialogView.findViewById<EditText>(R.id.etButtonLabel)
        val btnHold = dialogView.findViewById<TextView>(R.id.btnModeHold)
        val btnToggle = dialogView.findViewById<TextView>(R.id.btnModeToggle)

        val options = KeyScancodeCatalog.allOptions
        val adapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            options.map { it.displayName }
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.setTextColor(Color.parseColor("#FAFAFA"))
                tv.textSize = 12f
                tv.typeface = android.graphics.Typeface.MONOSPACE
                tv.setPadding(24, 16, 24, 16)
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                tv.setTextColor(Color.parseColor("#FAFAFA"))
                tv.setBackgroundColor(Color.parseColor("#18181B"))
                tv.textSize = 12f
                tv.typeface = android.graphics.Typeface.MONOSPACE
                tv.setPadding(28, 22, 28, 22)
                return tv
            }
        }
        spAction.adapter = adapter

        var chosenMode = TriggerMode.HOLD
        fun refreshModeButtons() {
            applySegmentStyle(btnHold, chosenMode == TriggerMode.HOLD)
            applySegmentStyle(btnToggle, chosenMode == TriggerMode.TOGGLE)
        }
        refreshModeButtons()

        btnHold.setOnClickListener {
            chosenMode = TriggerMode.HOLD
            refreshModeButtons()
        }
        btnToggle.setOnClickListener {
            chosenMode = TriggerMode.TOGGLE
            refreshModeButtons()
        }

        spAction.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val opt = options[position]
                etLabel.setText(opt.defaultLabel)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        val dialog = AlertDialog.Builder(this, R.style.VelxDialogTheme)
            .setView(dialogView)
            .setPositiveButton(R.string.add_btn_confirm) { _, _ ->
                val opt = options[spAction.selectedItemPosition]
                val label = etLabel.text.toString().trim().ifEmpty { opt.defaultLabel }.uppercase(Locale.US)
                val newControl = HudControl(
                    id = "custom_${UUID.randomUUID().toString().take(8)}",
                    label = label,
                    controlType = ControlType.BUTTON,
                    actionKind = opt.actionKind,
                    scancode = opt.scancode,
                    extended = opt.extended,
                    triggerMode = chosenMode,
                    xFraction = 0.50f,
                    yFraction = 0.45f,
                    sizeDp = 52f,
                    opacity = 0.88f
                )
                hudOverlayView.addControl(newControl)
                store.saveHudLayout(hudOverlayView.exportLayoutConfig(activePreset))
                if (!hudOverlayView.editMode) {
                    enterHudEditor()
                }
                syncEditorSliders(newControl)
            }
            .setNegativeButton(R.string.add_btn_cancel, null)
            .create()

        dialog.setOnDismissListener { applyImmersiveFullscreen() }
        dialog.show()
    }

    private fun setupKeyboardProxy() {
        etKeyboardProxy.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                dispatchKey(KeyScancodeCatalog.SC_ENTER, false, true)
                dispatchKey(KeyScancodeCatalog.SC_ENTER, false, false)
                hideSoftKeyboard()
                true
            } else {
                false
            }
        }

        etKeyboardProxy.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DEL -> {
                        dispatchKey(KeyScancodeCatalog.SC_BACKSPACE, false, true)
                        dispatchKey(KeyScancodeCatalog.SC_BACKSPACE, false, false)
                        return@setOnKeyListener true
                    }
                    KeyEvent.KEYCODE_ENTER -> {
                        dispatchKey(KeyScancodeCatalog.SC_ENTER, false, true)
                        dispatchKey(KeyScancodeCatalog.SC_ENTER, false, false)
                        return@setOnKeyListener true
                    }
                }
            }
            false
        }

        etKeyboardProxy.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (updatingKeyboardProxy || s.isNullOrEmpty()) return
                val text = s.toString()
                for (ch in text) {
                    if (ch == '\n') {
                        dispatchKey(KeyScancodeCatalog.SC_ENTER, false, true)
                        dispatchKey(KeyScancodeCatalog.SC_ENTER, false, false)
                    } else {
                        dispatchUnicode(ch.code)
                    }
                }
                updatingKeyboardProxy = true
                s.clear()
                updatingKeyboardProxy = false
            }
        })
    }

    private fun toggleSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        etKeyboardProxy.requestFocus()
        imm.showSoftInput(etKeyboardProxy, InputMethodManager.SHOW_FORCED)
    }

    private fun hideSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(etKeyboardProxy.windowToken, 0)
        etKeyboardProxy.clearFocus()
        applyImmersiveFullscreen()
    }

    private fun loadPresetConfiguration(preset: GamePreset) {
        activePreset = preset
        val hudLayout = store.loadHudLayout(preset)
        sensitivityConfig = store.loadSensitivity(preset)

        hudOverlayView.setLayoutConfig(hudLayout)
        hudOverlayView.setSensitivityConfig(sensitivityConfig)

        val other = if (preset == GamePreset.MINECRAFT) GamePreset.ROBLOX else GamePreset.MINECRAFT
        if (!webDirectTouchEnabled) {
            btnQuickMenuTrigger.text = "MENU · ${preset.shortLabel}"
        }
        btnMenuSwitchPreset.text = "Ganti Preset (${other.displayName})"
        syncSensitivityUi()
    }

    private fun startSessionConnection() {
        val dm = resources.displayMetrics
        val (targetW, targetH) = resolutionOption.resolveDimensions(dm.widthPixels, dm.heightPixels)

        hudOverlayView.setDesktopSize(targetW, targetH)
        noVncWebController?.setDesktopSize(targetW, targetH)

        tvConnectionStateTitle.text = getString(R.string.status_connecting)
        panelConnectionOverlay.visibility = View.VISIBLE

        when (protocol) {
            ResolvedProtocol.RDP -> {
                val (domain, user) = HostPortParser.splitDomainUser(username)
                tvConnectionStateDetail.text = "$host:$port · ${targetW}×${targetH} · ${activePreset.displayName}"
                rdpBridge?.connect(
                    host = host,
                    port = port,
                    username = user,
                    password = password,
                    domain = domain,
                    width = targetW,
                    height = targetH
                )
            }
            ResolvedProtocol.NOVNC_WEB -> {
                tvConnectionStateDetail.text = "[noVNC] $fullUrl"
                noVncWebController?.connect(fullUrl, password, targetW)
            }
            ResolvedProtocol.NOVNC_WS -> {
                tvConnectionStateDetail.text = "[noVNC-WS] $fullUrl"
                vncRfbClient?.connectWebSocket(fullUrl, password)
            }
            ResolvedProtocol.VNC_RAW -> {
                tvConnectionStateDetail.text = "[VNC] $host:$port"
                vncRfbClient?.connectRawTcp(host, port, password)
            }
        }
    }

    private fun disconnectAndFinish() {
        hudOverlayView.releaseAllInputs()
        rdpBridge?.disconnect()
        vncRfbClient?.disconnect()
        finish()
    }

    private fun applySegmentStyle(view: TextView, selected: Boolean) {
        view.isSelected = selected
        val colorRes = if (selected) R.color.accent_black else R.color.text_secondary
        view.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    // --- SurfaceHolder.Callback ---

    override fun surfaceCreated(holder: SurfaceHolder) {
        val surface = holder.surface
        if (surface != null && surface.isValid) {
            applySurfaceFrameRate(surface)
            rdpBridge?.setSurface(surface)
            vncRfbClient?.setSurface(surface)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        val surface = holder.surface
        if (surface != null && surface.isValid) {
            applySurfaceFrameRate(surface)
            rdpBridge?.setSurface(surface)
            vncRfbClient?.setSurface(surface)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        rdpBridge?.setSurface(null)
        vncRfbClient?.setSurface(null)
    }

    // --- NativeRdpBridge.Callback ---

    override fun onStateChanged(stateCode: Int, message: String) {
        mainHandler.post {
            if (destroyed || isFinishing) return@post
            when (stateCode) {
                NativeRdpBridge.STATE_CONNECTING -> {
                    tvConnectionStateTitle.text = getString(R.string.status_connecting)
                    tvConnectionStateTitle.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                    tvConnectionStateDetail.text = message
                    panelConnectionOverlay.visibility = View.VISIBLE
                }
                NativeRdpBridge.STATE_CONNECTED -> {
                    panelConnectionOverlay.visibility = View.GONE
                    applyImmersiveFullscreen()
                }
                NativeRdpBridge.STATE_DISCONNECTED -> {
                    finish()
                }
                NativeRdpBridge.STATE_ERROR -> {
                    hudOverlayView.releaseAllInputs()
                    tvConnectionStateTitle.text = "KONEKSI GAGAL"
                    tvConnectionStateTitle.setTextColor(ContextCompat.getColor(this, R.color.status_danger))
                    tvConnectionStateDetail.text = message
                    btnCancelConnect.text = "KEMBALI"
                    panelConnectionOverlay.visibility = View.VISIBLE
                }
            }
        }
    }

    override fun onDesktopResized(width: Int, height: Int) {
        mainHandler.post {
            if (destroyed || isFinishing) return@post
            hudOverlayView.setDesktopSize(width, height)
            noVncWebController?.setDesktopSize(width, height)
        }
    }

    companion object {
        const val EXTRA_PROTOCOL = "extra_protocol"
        const val EXTRA_FULL_URL = "extra_full_url"
        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_USERNAME = "extra_username"
        const val EXTRA_PASSWORD = "extra_password"
        const val EXTRA_PRESET = "extra_preset"
        const val EXTRA_RESOLUTION = "extra_resolution"
    }
}
