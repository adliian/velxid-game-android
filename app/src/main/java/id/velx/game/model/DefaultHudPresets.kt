package id.velx.game.model

object DefaultHudPresets {

    fun createDefaultLayout(preset: GamePreset): HudLayoutConfig = when (preset) {
        GamePreset.MINECRAFT -> HudLayoutConfig(
            preset = GamePreset.MINECRAFT,
            globalOpacity = 0.85f,
            controls = listOf(
                // Left thumb virtual WASD joystick
                HudControl(
                    id = "mc_joy",
                    label = "WASD",
                    controlType = ControlType.JOYSTICK,
                    xFraction = 0.14f,
                    yFraction = 0.72f,
                    sizeDp = 128f,
                    opacity = 0.88f
                ),
                // Left utility cluster: Sneak (Toggle), Sprint (Toggle), Drop (Q)
                HudControl(
                    id = "mc_sneak",
                    label = "SNK",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_LSHIFT,
                    triggerMode = TriggerMode.TOGGLE,
                    xFraction = 0.07f,
                    yFraction = 0.42f,
                    sizeDp = 48f
                ),
                HudControl(
                    id = "mc_sprint",
                    label = "SPR",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_LCTRL,
                    triggerMode = TriggerMode.TOGGLE,
                    xFraction = 0.15f,
                    yFraction = 0.42f,
                    sizeDp = 48f
                ),
                HudControl(
                    id = "mc_drop",
                    label = "Q",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_Q,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.23f,
                    yFraction = 0.42f,
                    sizeDp = 44f
                ),
                // Top-left quick system keys: ESC, F5
                HudControl(
                    id = "mc_esc",
                    label = "ESC",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_ESC,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.06f,
                    yFraction = 0.11f,
                    sizeDp = 42f
                ),
                HudControl(
                    id = "mc_f5",
                    label = "F5",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_F5,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.13f,
                    yFraction = 0.11f,
                    sizeDp = 42f
                ),
                // Right combat/build cluster: Attack (LMB), Use/Place (RMB), Jump (Space), Inventory (E)
                HudControl(
                    id = "mc_atk",
                    label = "ATK",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.MOUSE_LMB,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.80f,
                    yFraction = 0.56f,
                    sizeDp = 62f
                ),
                HudControl(
                    id = "mc_use",
                    label = "USE",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.MOUSE_RMB,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.91f,
                    yFraction = 0.50f,
                    sizeDp = 58f
                ),
                HudControl(
                    id = "mc_jump",
                    label = "JMP",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_SPACE,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.90f,
                    yFraction = 0.77f,
                    sizeDp = 66f
                ),
                HudControl(
                    id = "mc_inv",
                    label = "E",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_E,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.79f,
                    yFraction = 0.80f,
                    sizeDp = 48f
                ),
                // Compact Minecraft 1-9 hotbar centered at bottom
                HudControl(
                    id = "mc_hotbar",
                    label = "1-9",
                    controlType = ControlType.HOTBAR,
                    xFraction = 0.50f,
                    yFraction = 0.92f,
                    sizeDp = 36f,
                    opacity = 0.86f
                )
            )
        )

        GamePreset.ROBLOX -> HudLayoutConfig(
            preset = GamePreset.ROBLOX,
            globalOpacity = 0.85f,
            controls = listOf(
                // Left thumb virtual WASD joystick
                HudControl(
                    id = "rbx_joy",
                    label = "WASD",
                    controlType = ControlType.JOYSTICK,
                    xFraction = 0.14f,
                    yFraction = 0.72f,
                    sizeDp = 128f,
                    opacity = 0.88f
                ),
                // Top-left ESC & Shift-Lock toggle
                HudControl(
                    id = "rbx_esc",
                    label = "ESC",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_ESC,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.06f,
                    yFraction = 0.11f,
                    sizeDp = 42f
                ),
                HudControl(
                    id = "rbx_shift",
                    label = "SHF",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_LSHIFT,
                    triggerMode = TriggerMode.TOGGLE,
                    xFraction = 0.08f,
                    yFraction = 0.42f,
                    sizeDp = 52f
                ),
                // Right action cluster: Jump (Space), Interact (E), LMB, RMB, Zoom In/Out
                HudControl(
                    id = "rbx_jump",
                    label = "JMP",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_SPACE,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.90f,
                    yFraction = 0.77f,
                    sizeDp = 68f
                ),
                HudControl(
                    id = "rbx_interact",
                    label = "E",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.KEY,
                    scancode = KeyScancodeCatalog.SC_E,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.78f,
                    yFraction = 0.78f,
                    sizeDp = 52f
                ),
                HudControl(
                    id = "rbx_lmb",
                    label = "LMB",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.MOUSE_LMB,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.81f,
                    yFraction = 0.54f,
                    sizeDp = 58f
                ),
                HudControl(
                    id = "rbx_rmb",
                    label = "RMB",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.MOUSE_RMB,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.91f,
                    yFraction = 0.49f,
                    sizeDp = 54f
                ),
                HudControl(
                    id = "rbx_zoom_in",
                    label = "Z+",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.MOUSE_SCROLL_UP,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.92f,
                    yFraction = 0.25f,
                    sizeDp = 42f
                ),
                HudControl(
                    id = "rbx_zoom_out",
                    label = "Z-",
                    controlType = ControlType.BUTTON,
                    actionKind = ActionKind.MOUSE_SCROLL_DOWN,
                    triggerMode = TriggerMode.HOLD,
                    xFraction = 0.84f,
                    yFraction = 0.25f,
                    sizeDp = 42f
                )
            )
        )
    }

    fun createDefaultSensitivity(preset: GamePreset): SensitivityConfig = when (preset) {
        GamePreset.MINECRAFT -> SensitivityConfig(
            sensX = 1.2f,
            sensY = 1.2f,
            linked = true,
            lookMode = LookMode.FREE_LOOK
        )
        GamePreset.ROBLOX -> SensitivityConfig(
            sensX = 1.1f,
            sensY = 1.1f,
            linked = true,
            lookMode = LookMode.ROBLOX_RMB_LOOK
        )
    }
}
