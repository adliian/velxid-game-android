package id.velx.game.ui.connect

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import id.velx.game.R
import id.velx.game.data.LocalStore
import id.velx.game.model.ConnectionMode
import id.velx.game.model.ConnectionProfile
import id.velx.game.model.GamePreset
import id.velx.game.model.HostPortParser
import id.velx.game.model.ResolutionOption
import id.velx.game.ui.session.GameSessionActivity
import kotlin.math.roundToInt

/**
 * Screen 1 — Quick Connect (Tactical Dark, 100% offline).
 * Supports ALL RDP types (NLA, TLS, Legacy, xrdp, ngrok, Playit, FRP, Tailscale)
 * as well as noVNC Web URLs (http/https), noVNC WebSocket (ws/wss), and direct VNC (vnc://).
 */
class ConnectActivity : AppCompatActivity() {

    private lateinit var store: LocalStore

    private lateinit var btnProtoAuto: TextView
    private lateinit var btnProtoRdp: TextView
    private lateinit var btnProtoNoVnc: TextView

    private lateinit var etHostPort: EditText
    private lateinit var etUsername: EditText
    private lateinit var etPassword: EditText
    private lateinit var btnTogglePassword: ImageButton
    private lateinit var tvParsedEndpoint: TextView
    private lateinit var tvErrorBanner: TextView
    private lateinit var tvRefreshRateBadge: TextView

    private lateinit var btnPresetMinecraft: TextView
    private lateinit var btnPresetRoblox: TextView
    private lateinit var btnRes720p: TextView
    private lateinit var btnRes1080p: TextView
    private lateinit var btnResNative: TextView

    private lateinit var btnSaveProfile: Button
    private lateinit var btnConnectPlay: Button
    private lateinit var tvEmptyProfiles: TextView
    private lateinit var profilesContainer: LinearLayout

    private var selectedMode: ConnectionMode = ConnectionMode.AUTO
    private var selectedPreset: GamePreset = GamePreset.MINECRAFT
    private var selectedResolution: ResolutionOption = ResolutionOption.HD_720P
    private var passwordVisible: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_connect)

        store = LocalStore(this)
        bindViews()
        setupListeners()
        restoreLastFormState()
        renderProfiles()
        updateMaxRefreshRateBadge()
    }

    override fun onResume() {
        super.onResume()
        renderProfiles()
    }

    private fun bindViews() {
        btnProtoAuto = findViewById(R.id.btnProtoAuto)
        btnProtoRdp = findViewById(R.id.btnProtoRdp)
        btnProtoNoVnc = findViewById(R.id.btnProtoNoVnc)

        etHostPort = findViewById(R.id.etHostPort)
        etUsername = findViewById(R.id.etUsername)
        etPassword = findViewById(R.id.etPassword)
        btnTogglePassword = findViewById(R.id.btnTogglePassword)
        tvParsedEndpoint = findViewById(R.id.tvParsedEndpoint)
        tvErrorBanner = findViewById(R.id.tvErrorBanner)
        tvRefreshRateBadge = findViewById(R.id.tvRefreshRateBadge)

        btnPresetMinecraft = findViewById(R.id.btnPresetMinecraft)
        btnPresetRoblox = findViewById(R.id.btnPresetRoblox)
        btnRes720p = findViewById(R.id.btnRes720p)
        btnRes1080p = findViewById(R.id.btnRes1080p)
        btnResNative = findViewById(R.id.btnResNative)

        btnSaveProfile = findViewById(R.id.btnSaveProfile)
        btnConnectPlay = findViewById(R.id.btnConnectPlay)
        tvEmptyProfiles = findViewById(R.id.tvEmptyProfiles)
        profilesContainer = findViewById(R.id.profilesContainer)
    }

    private fun setupListeners() {
        btnProtoAuto.setOnClickListener { selectMode(ConnectionMode.AUTO) }
        btnProtoRdp.setOnClickListener { selectMode(ConnectionMode.RDP) }
        btnProtoNoVnc.setOnClickListener { selectMode(ConnectionMode.NOVNC) }

        etHostPort.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                clearError()
                updateParsedPreview(s?.toString().orEmpty())
            }
        })

        btnTogglePassword.setOnClickListener {
            passwordVisible = !passwordVisible
            val cursor = etPassword.selectionEnd.coerceAtLeast(0)
            etPassword.inputType = if (passwordVisible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            etPassword.typeface = android.graphics.Typeface.MONOSPACE
            etPassword.setSelection(cursor.coerceAtMost(etPassword.text.length))
            btnTogglePassword.setImageResource(
                if (passwordVisible) R.drawable.ic_eye_off else R.drawable.ic_eye
            )
        }

        btnPresetMinecraft.setOnClickListener { selectPreset(GamePreset.MINECRAFT) }
        btnPresetRoblox.setOnClickListener { selectPreset(GamePreset.ROBLOX) }

        btnRes720p.setOnClickListener { selectResolution(ResolutionOption.HD_720P) }
        btnRes1080p.setOnClickListener { selectResolution(ResolutionOption.FHD_1080P) }
        btnResNative.setOnClickListener { selectResolution(ResolutionOption.NATIVE) }

        btnSaveProfile.setOnClickListener {
            val profile = buildProfileFromForm() ?: return@setOnClickListener
            store.upsertProfile(profile)
            renderProfiles()
        }

        btnConnectPlay.setOnClickListener {
            val profile = buildProfileFromForm() ?: return@setOnClickListener
            store.saveLastForm(
                etHostPort.text.toString(),
                profile.username,
                profile.password,
                profile.preset,
                profile.resolution,
                profile.mode
            )
            store.upsertProfile(profile)
            launchSession(profile)
        }
    }

    private fun restoreLastFormState() {
        selectMode(store.loadLastMode())
        etHostPort.setText(store.loadLastHost())
        etUsername.setText(store.loadLastUser())
        etPassword.setText(store.loadLastPass())
        selectPreset(store.loadLastPreset())
        selectResolution(store.loadLastResolution())
        updateParsedPreview(etHostPort.text.toString())
    }

    private fun selectMode(mode: ConnectionMode) {
        selectedMode = mode
        applySegmentStyle(btnProtoAuto, mode == ConnectionMode.AUTO)
        applySegmentStyle(btnProtoRdp, mode == ConnectionMode.RDP)
        applySegmentStyle(btnProtoNoVnc, mode == ConnectionMode.NOVNC)
        updateParsedPreview(etHostPort.text.toString())
    }

    private fun updateParsedPreview(raw: String) {
        val parsed = HostPortParser.parse(raw, selectedMode)
        if (parsed != null) {
            val shortTarget = if (parsed.display.length > 26) {
                parsed.display.take(23) + "…"
            } else {
                parsed.display
            }
            tvParsedEndpoint.text = "[${parsed.protocol.badge}] $shortTarget"
            tvParsedEndpoint.visibility = View.VISIBLE
        } else {
            tvParsedEndpoint.visibility = View.GONE
        }
    }

    private fun selectPreset(preset: GamePreset) {
        selectedPreset = preset
        applySegmentStyle(btnPresetMinecraft, preset == GamePreset.MINECRAFT)
        applySegmentStyle(btnPresetRoblox, preset == GamePreset.ROBLOX)
    }

    private fun selectResolution(res: ResolutionOption) {
        selectedResolution = res
        applySegmentStyle(btnRes720p, res == ResolutionOption.HD_720P)
        applySegmentStyle(btnRes1080p, res == ResolutionOption.FHD_1080P)
        applySegmentStyle(btnResNative, res == ResolutionOption.NATIVE)
    }

    private fun applySegmentStyle(view: TextView, selected: Boolean) {
        view.isSelected = selected
        val textColor = if (selected) R.color.accent_black else R.color.text_secondary
        view.setTextColor(ContextCompat.getColor(this, textColor))
    }

    private fun buildProfileFromForm(): ConnectionProfile? {
        val raw = etHostPort.text.toString().trim()
        val parsed = HostPortParser.parse(raw, selectedMode)
        if (parsed == null) {
            showError(getString(R.string.err_invalid_host))
            return null
        }
        clearError()
        return ConnectionProfile(
            rawAddress = raw,
            host = parsed.host,
            port = parsed.port,
            username = etUsername.text.toString().trim(),
            password = etPassword.text.toString(),
            preset = selectedPreset,
            resolution = selectedResolution,
            mode = selectedMode,
            resolvedProtocol = parsed.protocol,
            fullUrl = parsed.fullUrl
        )
    }

    private fun renderProfiles() {
        val profiles = store.getProfiles()
        profilesContainer.removeAllViews()

        if (profiles.isEmpty()) {
            tvEmptyProfiles.visibility = View.VISIBLE
            return
        }
        tvEmptyProfiles.visibility = View.GONE

        val inflater = LayoutInflater.from(this)
        for (profile in profiles) {
            val row = inflater.inflate(R.layout.item_saved_profile, profilesContainer, false)
            val tvEndpoint = row.findViewById<TextView>(R.id.tvProfileEndpoint)
            val tvMeta = row.findViewById<TextView>(R.id.tvProfileMeta)
            val clickArea = row.findViewById<View>(R.id.profileClickArea)
            val btnQuickPlay = row.findViewById<View>(R.id.btnProfileQuickPlay)
            val btnDelete = row.findViewById<View>(R.id.btnProfileDelete)

            tvEndpoint.text = profile.displayTitle
            val userPart = if (profile.username.isNotBlank()) "${profile.username} · " else ""
            tvMeta.text = "[${profile.resolvedProtocol.badge}] $userPart${profile.preset.displayName} · ${profile.resolution.label}"

            clickArea.setOnClickListener {
                selectMode(profile.mode)
                etHostPort.setText(profile.rawAddress.ifBlank { profile.endpointDisplay })
                etUsername.setText(profile.username)
                etPassword.setText(profile.password)
                selectPreset(profile.preset)
                selectResolution(profile.resolution)
                clearError()
            }

            btnQuickPlay.setOnClickListener {
                store.saveLastForm(
                    profile.rawAddress.ifBlank { profile.endpointDisplay },
                    profile.username,
                    profile.password,
                    profile.preset,
                    profile.resolution,
                    profile.mode
                )
                launchSession(profile)
            }

            btnDelete.setOnClickListener {
                store.deleteProfile(profile.id)
                renderProfiles()
            }

            profilesContainer.addView(row)
        }
    }

    private fun launchSession(profile: ConnectionProfile) {
        val intent = Intent(this, GameSessionActivity::class.java).apply {
            putExtra(GameSessionActivity.EXTRA_PROTOCOL, profile.resolvedProtocol.id)
            putExtra(GameSessionActivity.EXTRA_FULL_URL, profile.fullUrl)
            putExtra(GameSessionActivity.EXTRA_HOST, profile.host)
            putExtra(GameSessionActivity.EXTRA_PORT, profile.port)
            putExtra(GameSessionActivity.EXTRA_USERNAME, profile.username)
            putExtra(GameSessionActivity.EXTRA_PASSWORD, profile.password)
            putExtra(GameSessionActivity.EXTRA_PRESET, profile.preset.id)
            putExtra(GameSessionActivity.EXTRA_RESOLUTION, profile.resolution.id)
        }
        startActivity(intent)
    }

    private fun updateMaxRefreshRateBadge() {
        val maxHz = getMaxSupportedRefreshRate().roundToInt().coerceAtLeast(60)
        tvRefreshRateBadge.text = "${maxHz}Hz"
    }

    private fun getMaxSupportedRefreshRate(): Float {
        val activeDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return 60f
        return activeDisplay.supportedModes.maxOfOrNull { it.refreshRate } ?: activeDisplay.refreshRate
    }

    private fun showError(msg: String) {
        tvErrorBanner.text = msg
        tvErrorBanner.visibility = View.VISIBLE
    }

    private fun clearError() {
        tvErrorBanner.visibility = View.GONE
    }
}
