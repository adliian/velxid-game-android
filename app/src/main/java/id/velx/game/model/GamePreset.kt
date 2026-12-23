package id.velx.game.model

enum class GamePreset(val id: String, val displayName: String, val shortLabel: String) {
    MINECRAFT("minecraft", "Minecraft", "MC"),
    ROBLOX("roblox", "Roblox", "RBX");

    companion object {
        fun fromId(id: String?): GamePreset =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: MINECRAFT
    }
}

enum class ResolutionOption(val id: String, val label: String, val fixedWidth: Int, val fixedHeight: Int) {
    HD_720P("720p", "720p", 1280, 720),
    FHD_1080P("1080p", "1080p", 1920, 1080),
    NATIVE("native", "Native", 0, 0);

    fun resolveDimensions(screenWidthPx: Int, screenHeightPx: Int): Pair<Int, Int> {
        if (this != NATIVE) return fixedWidth to fixedHeight
        val landscapeW = maxOf(screenWidthPx, screenHeightPx).coerceAtLeast(1280)
        val landscapeH = minOf(screenWidthPx, screenHeightPx).coerceAtLeast(720)
        // Align to even pixel dimensions required by H.264/AVC420 hardware codecs
        return (landscapeW and 1.inv()) to (landscapeH and 1.inv())
    }

    companion object {
        fun fromId(id: String?): ResolutionOption =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: HD_720P
    }
}

enum class ConnectionMode(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    RDP("rdp", "RDP"),
    NOVNC("novnc", "noVNC");

    companion object {
        fun fromId(id: String?): ConnectionMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
    }
}

enum class ResolvedProtocol(val id: String, val badge: String) {
    RDP("rdp", "RDP"),
    NOVNC_WEB("novnc_web", "noVNC"),
    NOVNC_WS("novnc_ws", "noVNC-WS"),
    VNC_RAW("vnc_raw", "VNC");

    companion object {
        fun fromId(id: String?): ResolvedProtocol =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: RDP
    }
}
