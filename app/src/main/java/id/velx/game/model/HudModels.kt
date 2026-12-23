package id.velx.game.model

enum class ControlType(val id: String) {
    JOYSTICK("joystick"),
    BUTTON("button"),
    HOTBAR("hotbar");

    companion object {
        fun fromId(id: String?): ControlType =
            entries.firstOrNull { it.id == id } ?: BUTTON
    }
}

enum class ActionKind(val id: String, val displayName: String) {
    KEY("key", "Tombol Keyboard"),
    MOUSE_LMB("mouse_lmb", "Mouse Klik Kiri (LMB)"),
    MOUSE_RMB("mouse_rmb", "Mouse Klik Kanan (RMB)"),
    MOUSE_MMB("mouse_mmb", "Mouse Klik Tengah (MMB)"),
    MOUSE_SCROLL_UP("mouse_scroll_up", "Mouse Scroll Atas (Zoom In)"),
    MOUSE_SCROLL_DOWN("mouse_scroll_down", "Mouse Scroll Bawah (Zoom Out)");

    companion object {
        fun fromId(id: String?): ActionKind =
            entries.firstOrNull { it.id == id } ?: KEY
    }
}

enum class TriggerMode(val id: String, val label: String) {
    HOLD("hold", "Hold (Tahan)"),
    TOGGLE("toggle", "Toggle (Kunci)");

    companion object {
        fun fromId(id: String?): TriggerMode =
            entries.firstOrNull { it.id == id } ?: HOLD
    }
}

enum class LookMode(val id: String, val label: String) {
    FREE_LOOK("free_look", "Kamera 3D (Free Look)"),
    ROBLOX_RMB_LOOK("roblox_rmb", "Kamera Roblox (Drag RMB)"),
    CURSOR_MODE("cursor", "Mode Kursor (Menu/Inv)");

    companion object {
        fun fromId(id: String?): LookMode =
            entries.firstOrNull { it.id == id } ?: FREE_LOOK
    }
}

data class HudControl(
    val id: String,
    val label: String,
    val controlType: ControlType,
    val actionKind: ActionKind = ActionKind.KEY,
    val scancode: Int = 0,
    val extended: Boolean = false,
    val triggerMode: TriggerMode = TriggerMode.HOLD,
    // Normalized center position in [0.0..1.0] relative to HUD canvas
    val xFraction: Float,
    val yFraction: Float,
    // Diameter or width base in dp (36..160)
    val sizeDp: Float,
    // Per-control opacity multiplier (0.15..1.0)
    val opacity: Float = 0.85f
)

data class HudLayoutConfig(
    val preset: GamePreset,
    val globalOpacity: Float = 0.85f,
    val controls: List<HudControl>
)

data class SensitivityConfig(
    val sensX: Float = 1.0f,
    val sensY: Float = 1.0f,
    val linked: Boolean = true,
    val lookMode: LookMode = LookMode.FREE_LOOK
)

data class ActionOption(
    val displayName: String,
    val defaultLabel: String,
    val actionKind: ActionKind,
    val scancode: Int = 0,
    val extended: Boolean = false
)

/**
 * Windows RDP XT Set 1 keyboard scancodes + Mouse action mappings for "+ Tambah Tombol".
 */
object KeyScancodeCatalog {
    // Frequently referenced scancodes for joystick & hotbar
    const val SC_ESC = 0x01
    const val SC_1 = 0x02
    const val SC_2 = 0x03
    const val SC_3 = 0x04
    const val SC_4 = 0x05
    const val SC_5 = 0x06
    const val SC_6 = 0x07
    const val SC_7 = 0x08
    const val SC_8 = 0x09
    const val SC_9 = 0x0A
    const val SC_0 = 0x0B
    const val SC_BACKSPACE = 0x0E
    const val SC_TAB = 0x0F
    const val SC_Q = 0x10
    const val SC_W = 0x11
    const val SC_E = 0x12
    const val SC_R = 0x13
    const val SC_T = 0x14
    const val SC_Y = 0x15
    const val SC_U = 0x16
    const val SC_I = 0x17
    const val SC_O = 0x18
    const val SC_P = 0x19
    const val SC_ENTER = 0x1C
    const val SC_LCTRL = 0x1D
    const val SC_A = 0x1E
    const val SC_S = 0x1F
    const val SC_D = 0x20
    const val SC_F = 0x21
    const val SC_G = 0x22
    const val SC_H = 0x23
    const val SC_J = 0x24
    const val SC_K = 0x25
    const val SC_L = 0x26
    const val SC_LSHIFT = 0x2A
    const val SC_Z = 0x2C
    const val SC_X = 0x2D
    const val SC_C = 0x2E
    const val SC_V = 0x2F
    const val SC_B = 0x30
    const val SC_N = 0x31
    const val SC_M = 0x32
    const val SC_LALT = 0x38
    const val SC_SPACE = 0x39
    const val SC_F1 = 0x3B
    const val SC_F2 = 0x3C
    const val SC_F3 = 0x3D
    const val SC_F4 = 0x3E
    const val SC_F5 = 0x3F
    const val SC_F6 = 0x40
    const val SC_F7 = 0x41
    const val SC_F8 = 0x42
    const val SC_F9 = 0x43
    const val SC_F10 = 0x44
    const val SC_F11 = 0x57
    const val SC_F12 = 0x58
    const val SC_SLASH = 0x35

    // Extended arrow keys (extended = true)
    const val SC_UP = 0x48
    const val SC_LEFT = 0x4B
    const val SC_RIGHT = 0x4D
    const val SC_DOWN = 0x50

    val allOptions: List<ActionOption> = listOf(
        // Mouse actions first for fast gaming customization
        ActionOption("Mouse: Klik Kiri (LMB)", "LMB", ActionKind.MOUSE_LMB),
        ActionOption("Mouse: Klik Kanan (RMB)", "RMB", ActionKind.MOUSE_RMB),
        ActionOption("Mouse: Klik Tengah (MMB)", "MMB", ActionKind.MOUSE_MMB),
        ActionOption("Mouse: Scroll Atas (Zoom In)", "Z+", ActionKind.MOUSE_SCROLL_UP),
        ActionOption("Mouse: Scroll Bawah (Zoom Out)", "Z-", ActionKind.MOUSE_SCROLL_DOWN),

        // Core gameplay keys
        ActionOption("Key: SPACE (Lompat)", "JMP", ActionKind.KEY, SC_SPACE),
        ActionOption("Key: SHIFT (Sneak / Shift-Lock)", "SHF", ActionKind.KEY, SC_LSHIFT),
        ActionOption("Key: CTRL (Sprint)", "CTL", ActionKind.KEY, SC_LCTRL),
        ActionOption("Key: ALT", "ALT", ActionKind.KEY, SC_LALT),
        ActionOption("Key: TAB", "TAB", ActionKind.KEY, SC_TAB),
        ActionOption("Key: ESC", "ESC", ActionKind.KEY, SC_ESC),
        ActionOption("Key: ENTER", "ENT", ActionKind.KEY, SC_ENTER),
        ActionOption("Key: BACKSPACE", "BSP", ActionKind.KEY, SC_BACKSPACE),
        ActionOption("Key: / (Chat Command)", "/", ActionKind.KEY, SC_SLASH),

        // Letters A-Z
        ActionOption("Key: A", "A", ActionKind.KEY, SC_A),
        ActionOption("Key: B", "B", ActionKind.KEY, SC_B),
        ActionOption("Key: C", "C", ActionKind.KEY, SC_C),
        ActionOption("Key: D", "D", ActionKind.KEY, SC_D),
        ActionOption("Key: E", "E", ActionKind.KEY, SC_E),
        ActionOption("Key: F", "F", ActionKind.KEY, SC_F),
        ActionOption("Key: G", "G", ActionKind.KEY, SC_G),
        ActionOption("Key: H", "H", ActionKind.KEY, SC_H),
        ActionOption("Key: I", "I", ActionKind.KEY, SC_I),
        ActionOption("Key: J", "J", ActionKind.KEY, SC_J),
        ActionOption("Key: K", "K", ActionKind.KEY, SC_K),
        ActionOption("Key: L", "L", ActionKind.KEY, SC_L),
        ActionOption("Key: M", "M", ActionKind.KEY, SC_M),
        ActionOption("Key: N", "N", ActionKind.KEY, SC_N),
        ActionOption("Key: O", "O", ActionKind.KEY, SC_O),
        ActionOption("Key: P", "P", ActionKind.KEY, SC_P),
        ActionOption("Key: Q", "Q", ActionKind.KEY, SC_Q),
        ActionOption("Key: R", "R", ActionKind.KEY, SC_R),
        ActionOption("Key: S", "S", ActionKind.KEY, SC_S),
        ActionOption("Key: T", "T", ActionKind.KEY, SC_T),
        ActionOption("Key: U", "U", ActionKind.KEY, SC_U),
        ActionOption("Key: V", "V", ActionKind.KEY, SC_V),
        ActionOption("Key: W", "W", ActionKind.KEY, SC_W),
        ActionOption("Key: X", "X", ActionKind.KEY, SC_X),
        ActionOption("Key: Y", "Y", ActionKind.KEY, SC_Y),
        ActionOption("Key: Z", "Z", ActionKind.KEY, SC_Z),

        // Digits 1-9, 0
        ActionOption("Key: 1", "1", ActionKind.KEY, SC_1),
        ActionOption("Key: 2", "2", ActionKind.KEY, SC_2),
        ActionOption("Key: 3", "3", ActionKind.KEY, SC_3),
        ActionOption("Key: 4", "4", ActionKind.KEY, SC_4),
        ActionOption("Key: 5", "5", ActionKind.KEY, SC_5),
        ActionOption("Key: 6", "6", ActionKind.KEY, SC_6),
        ActionOption("Key: 7", "7", ActionKind.KEY, SC_7),
        ActionOption("Key: 8", "8", ActionKind.KEY, SC_8),
        ActionOption("Key: 9", "9", ActionKind.KEY, SC_9),
        ActionOption("Key: 0", "0", ActionKind.KEY, SC_0),

        // Function keys F1-F12
        ActionOption("Key: F1", "F1", ActionKind.KEY, SC_F1),
        ActionOption("Key: F2", "F2", ActionKind.KEY, SC_F2),
        ActionOption("Key: F3 (Debug MC)", "F3", ActionKind.KEY, SC_F3),
        ActionOption("Key: F4", "F4", ActionKind.KEY, SC_F4),
        ActionOption("Key: F5 (Kamera MC)", "F5", ActionKind.KEY, SC_F5),
        ActionOption("Key: F6", "F6", ActionKind.KEY, SC_F6),
        ActionOption("Key: F7", "F7", ActionKind.KEY, SC_F7),
        ActionOption("Key: F8", "F8", ActionKind.KEY, SC_F8),
        ActionOption("Key: F9", "F9", ActionKind.KEY, SC_F9),
        ActionOption("Key: F10", "F10", ActionKind.KEY, SC_F10),
        ActionOption("Key: F11", "F11", ActionKind.KEY, SC_F11),
        ActionOption("Key: F12", "F12", ActionKind.KEY, SC_F12),

        // Arrow keys (extended)
        ActionOption("Key: Panah Atas", "UP", ActionKind.KEY, SC_UP, extended = true),
        ActionOption("Key: Panah Bawah", "DN", ActionKind.KEY, SC_DOWN, extended = true),
        ActionOption("Key: Panah Kiri", "LT", ActionKind.KEY, SC_LEFT, extended = true),
        ActionOption("Key: Panah Kanan", "RT", ActionKind.KEY, SC_RIGHT, extended = true)
    )
}
