package id.velx.game.data

import android.content.Context
import id.velx.game.model.ActionKind
import id.velx.game.model.ConnectionMode
import id.velx.game.model.ConnectionProfile
import id.velx.game.model.ControlType
import id.velx.game.model.DefaultHudPresets
import id.velx.game.model.GamePreset
import id.velx.game.model.HudControl
import id.velx.game.model.HudLayoutConfig
import id.velx.game.model.LookMode
import id.velx.game.model.ResolutionOption
import id.velx.game.model.ResolvedProtocol
import id.velx.game.model.SensitivityConfig
import id.velx.game.model.TriggerMode
import org.json.JSONArray
import org.json.JSONObject

/**
 * 100% offline local persistence backed by SharedPreferences + org.json (zero external JSON library).
 */
class LocalStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // --- Saved Connection Profiles ---

    fun getProfiles(): List<ConnectionProfile> {
        val raw = prefs.getString(KEY_PROFILES, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        ConnectionProfile(
                            id = o.optString("id"),
                            name = o.optString("name"),
                            rawAddress = o.optString("rawAddress"),
                            host = o.optString("host"),
                            port = o.optInt("port", 3389),
                            username = o.optString("username"),
                            password = o.optString("password"),
                            preset = GamePreset.fromId(o.optString("preset")),
                            resolution = ResolutionOption.fromId(o.optString("resolution")),
                            mode = ConnectionMode.fromId(o.optString("mode")),
                            resolvedProtocol = ResolvedProtocol.fromId(o.optString("resolvedProtocol")),
                            fullUrl = o.optString("fullUrl")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun upsertProfile(profile: ConnectionProfile) {
        val current = getProfiles().toMutableList()
        val idx = current.indexOfFirst {
            it.id == profile.id || (
                it.resolvedProtocol == profile.resolvedProtocol &&
                    it.endpointDisplay.equals(profile.endpointDisplay, ignoreCase = true) &&
                    it.username == profile.username
                )
        }
        if (idx >= 0) {
            current[idx] = profile.copy(id = current[idx].id)
        } else {
            current.add(0, profile)
        }
        saveProfiles(current)
    }

    fun deleteProfile(profileId: String) {
        val filtered = getProfiles().filterNot { it.id == profileId }
        saveProfiles(filtered)
    }

    private fun saveProfiles(profiles: List<ConnectionProfile>) {
        val arr = JSONArray()
        profiles.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("rawAddress", p.rawAddress)
                    put("host", p.host)
                    put("port", p.port)
                    put("username", p.username)
                    put("password", p.password)
                    put("preset", p.preset.id)
                    put("resolution", p.resolution.id)
                    put("mode", p.mode.id)
                    put("resolvedProtocol", p.resolvedProtocol.id)
                    put("fullUrl", p.fullUrl)
                }
            )
        }
        prefs.edit().putString(KEY_PROFILES, arr.toString()).apply()
    }

    // --- Last Connect Form State ---

    fun saveLastForm(
        hostInput: String,
        username: String,
        password: String,
        preset: GamePreset,
        resolution: ResolutionOption,
        mode: ConnectionMode
    ) {
        prefs.edit()
            .putString(KEY_LAST_HOST, hostInput)
            .putString(KEY_LAST_USER, username)
            .putString(KEY_LAST_PASS, password)
            .putString(KEY_LAST_PRESET, preset.id)
            .putString(KEY_LAST_RES, resolution.id)
            .putString(KEY_LAST_MODE, mode.id)
            .apply()
    }

    fun loadLastHost(): String = prefs.getString(KEY_LAST_HOST, "") ?: ""
    fun loadLastUser(): String = prefs.getString(KEY_LAST_USER, "") ?: ""
    fun loadLastPass(): String = prefs.getString(KEY_LAST_PASS, "") ?: ""
    fun loadLastPreset(): GamePreset = GamePreset.fromId(prefs.getString(KEY_LAST_PRESET, null))
    fun loadLastResolution(): ResolutionOption = ResolutionOption.fromId(prefs.getString(KEY_LAST_RES, null))
    fun loadLastMode(): ConnectionMode = ConnectionMode.fromId(prefs.getString(KEY_LAST_MODE, null))

    // --- Per-Preset HUD Layouts ---

    fun loadHudLayout(preset: GamePreset): HudLayoutConfig {
        val raw = prefs.getString(hudKey(preset), null) ?: return DefaultHudPresets.createDefaultLayout(preset)
        return try {
            val root = JSONObject(raw)
            val globalOpacity = root.optDouble("globalOpacity", 0.85).toFloat().coerceIn(0.15f, 1.0f)
            val arr = root.getJSONArray("controls")
            val controls = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        HudControl(
                            id = o.optString("id"),
                            label = o.optString("label"),
                            controlType = ControlType.fromId(o.optString("controlType")),
                            actionKind = ActionKind.fromId(o.optString("actionKind")),
                            scancode = o.optInt("scancode", 0),
                            extended = o.optBoolean("extended", false),
                            triggerMode = TriggerMode.fromId(o.optString("triggerMode")),
                            xFraction = o.optDouble("xFraction", 0.5).toFloat().coerceIn(0.03f, 0.97f),
                            yFraction = o.optDouble("yFraction", 0.5).toFloat().coerceIn(0.05f, 0.95f),
                            sizeDp = o.optDouble("sizeDp", 52.0).toFloat().coerceIn(28f, 180f),
                            opacity = o.optDouble("opacity", 0.85).toFloat().coerceIn(0.15f, 1.0f)
                        )
                    )
                }
            }
            if (controls.isEmpty()) DefaultHudPresets.createDefaultLayout(preset)
            else HudLayoutConfig(preset = preset, globalOpacity = globalOpacity, controls = controls)
        } catch (_: Exception) {
            DefaultHudPresets.createDefaultLayout(preset)
        }
    }

    fun saveHudLayout(layout: HudLayoutConfig) {
        val arr = JSONArray()
        layout.controls.forEach { c ->
            arr.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("label", c.label)
                    put("controlType", c.controlType.id)
                    put("actionKind", c.actionKind.id)
                    put("scancode", c.scancode)
                    put("extended", c.extended)
                    put("triggerMode", c.triggerMode.id)
                    put("xFraction", c.xFraction.toDouble())
                    put("yFraction", c.yFraction.toDouble())
                    put("sizeDp", c.sizeDp.toDouble())
                    put("opacity", c.opacity.toDouble())
                }
            )
        }
        val root = JSONObject().apply {
            put("globalOpacity", layout.globalOpacity.toDouble())
            put("controls", arr)
        }
        prefs.edit().putString(hudKey(layout.preset), root.toString()).apply()
    }

    fun resetHudLayout(preset: GamePreset): HudLayoutConfig {
        val def = DefaultHudPresets.createDefaultLayout(preset)
        prefs.edit().remove(hudKey(preset)).apply()
        return def
    }

    // --- Per-Preset Camera Sensitivity & Look Mode ---

    fun loadSensitivity(preset: GamePreset): SensitivityConfig {
        val raw = prefs.getString(sensKey(preset), null) ?: return DefaultHudPresets.createDefaultSensitivity(preset)
        return try {
            val o = JSONObject(raw)
            SensitivityConfig(
                sensX = o.optDouble("sensX", 1.1).toFloat().coerceIn(0.1f, 5.0f),
                sensY = o.optDouble("sensY", 1.1).toFloat().coerceIn(0.1f, 5.0f),
                linked = o.optBoolean("linked", true),
                lookMode = LookMode.fromId(o.optString("lookMode"))
            )
        } catch (_: Exception) {
            DefaultHudPresets.createDefaultSensitivity(preset)
        }
    }

    fun saveSensitivity(preset: GamePreset, config: SensitivityConfig) {
        val o = JSONObject().apply {
            put("sensX", config.sensX.toDouble())
            put("sensY", config.sensY.toDouble())
            put("linked", config.linked)
            put("lookMode", config.lookMode.id)
        }
        prefs.edit().putString(sensKey(preset), o.toString()).apply()
    }

    private fun hudKey(preset: GamePreset) = "hud_layout_${preset.id}"
    private fun sensKey(preset: GamePreset) = "sens_config_${preset.id}"

    companion object {
        private const val PREFS_NAME = "velxid_game_store_v1"
        private const val KEY_PROFILES = "saved_profiles"
        private const val KEY_LAST_HOST = "last_host"
        private const val KEY_LAST_USER = "last_user"
        private const val KEY_LAST_PASS = "last_pass"
        private const val KEY_LAST_PRESET = "last_preset"
        private const val KEY_LAST_RES = "last_res"
        private const val KEY_LAST_MODE = "last_mode"
    }
}
