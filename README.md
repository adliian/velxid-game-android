# VELXID GAME (`id.velx.game`)

Ultra-lightweight Android Native RDP gaming client built specifically for **Minecraft** and **Roblox**.

## Key Architecture
- **100% Offline & Bloat-Free:** Zero login/accounts, zero Firebase, zero ads/analytics, minimal AndroidX (`core-ktx` + `appcompat`).
- **Tactical Dark UI:** `#09090B` background, `#121215` surface, `1dp #27272A` borders, `#FAFAFA` text, `#FFFFFF` primary CTA, `#22C55E` active, `#EF4444` danger.
- **Native Engine (Kotlin + C++ JNI + FreeRDP 3.x):**
  - Static OpenSSL 3.4.0 + FreeRDP 3.10.3 + `libmediandk` (`AMediaCodec` H.264/AVC420 hardware decoding).
  - Permanent Gaming Mode: UDP Multitransport (`FECR`/`FECL`/`UDP_PREFERRED`) with automatic TCP fallback (LAN, Tailscale, ngrok, Playit, FRP), self-signed certificate auto-accept, Windows visual bloat disabled.
  - Uncapped FPS rendering (`PIXEL_FORMAT_RGBX32` -> `WINDOW_FORMAT_RGBX_8888`) directly to `ANativeWindow` + hardware max refresh rate lock (`preferredDisplayModeId` & `Surface.setFrameRate`).
  - No duplicate `JNI_OnLoad` (captures `JavaVM*` via `env->GetJavaVM` to avoid `libwinpr3.a` linker symbol collision).
- **Gameplay Controls & HUD:**
  - Permanent touch pass-through **`VELXID`** watermark.
  - Camera sensitivity (`0.1x–5.0x` synced or independent X/Y) + `Free Look`, `Roblox RMB`, and `Cursor Mode`.
  - Live **Edit HUD** (drag & drop, resize, per-item & global opacity, `+ Tambah Tombol` with Keyboard/Mouse Hold/Toggle mappings, delete, reset, per-preset JSON save).
  - Ready-to-play **Minecraft** and **Roblox** presets.

## Build Locally
1. Install Android SDK 35, NDK `27.2.12479018`, CMake `3.22.1`, Ninja, and JDK 17.
2. Build static OpenSSL + FreeRDP 3 libraries for `arm64-v8a` and `armeabi-v7a`:
   ```bash
   export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"
   ./scripts/build_freerdp_android.sh
   ```
3. Assemble Debug & Release APKs:
   ```bash
   gradle assembleDebug assembleRelease
   ```

## GitHub Actions CI
Workflow [build-apk.yml](.github/workflows/build-apk.yml) automatically builds & caches static FreeRDP 3 + OpenSSL and uploads both Debug and Release APKs as artifacts.
