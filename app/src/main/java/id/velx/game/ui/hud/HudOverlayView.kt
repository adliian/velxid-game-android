package id.velx.game.ui.hud

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import id.velx.game.model.ActionKind
import id.velx.game.model.ControlType
import id.velx.game.model.HudControl
import id.velx.game.model.HudLayoutConfig
import id.velx.game.model.KeyScancodeCatalog
import id.velx.game.model.LookMode
import id.velx.game.model.SensitivityConfig
import id.velx.game.model.TriggerMode
import id.velx.game.rdp.NativeRdpBridge
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Lightweight zero-allocation-in-onDraw Canvas HUD overlay supporting:
 * - Simultaneous multi-touch virtual joystick (WASD), buttons (Hold/Toggle), and 1-9 Hotbar
 * - Right/open-area 3D Camera Look (Free Look, Roblox RMB-Look) & Cursor Mode
 * - Live Edit HUD mode (drag & drop, selection, resize, per-item & global opacity)
 */
class HudOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface InputListener {
        fun onKeyEvent(scancode: Int, extended: Boolean, pressed: Boolean)
        fun onMouseAbsolute(x: Int, y: Int, flags: Int)
        fun onMouseRelative(dx: Float, dy: Float, buttonFlags: Int)
        fun onMouseWheel(delta: Int)
    }

    interface EditorListener {
        fun onControlSelected(control: HudControl?)
    }

    var inputListener: InputListener? = null
    var editorListener: EditorListener? = null

    private val density = resources.displayMetrics.density
    private val controls = mutableListOf<HudControl>()
    private var globalOpacity = 0.85f
    private var sensitivity = SensitivityConfig()
    private var desktopWidth = 1280
    private var desktopHeight = 720

    var editMode: Boolean = false
        set(value) {
            if (field != value) {
                releaseAllInputs()
                field = value
                if (!value) {
                    selectedControlId = null
                    draggingEditPointerId = MotionEvent.INVALID_POINTER_ID
                    editorListener?.onControlSelected(null)
                }
                invalidate()
            }
        }

    var selectedControlId: String? = null
        private set

    // Active pointer tracking (play mode)
    private val pointerToControlId = mutableMapOf<Int, String>()
    private val pressedButtonIds = mutableSetOf<String>()
    private val toggledActiveIds = mutableSetOf<String>()

    // Joystick state
    private var joyPointerId = MotionEvent.INVALID_POINTER_ID
    private var joyControlId: String? = null
    private var joyKnobOffsetX = 0f
    private var joyKnobOffsetY = 0f
    private var joyW = false
    private var joyA = false
    private var joyS = false
    private var joyD = false

    // Hotbar state
    private var activeHotbarSlot = 0 // 0..8 -> keys 1..9

    // Camera / Cursor touch state
    private var cameraPointerId = MotionEvent.INVALID_POINTER_ID
    private var cameraLastX = 0f
    private var cameraLastY = 0f
    private var cameraDownX = 0f
    private var cameraDownY = 0f
    private var cameraMoved = false
    private var robloxRmbHeld = false

    // Edit mode drag state
    private var draggingEditPointerId = MotionEvent.INVALID_POINTER_ID
    private var dragOffsetX = 0f
    private var dragOffsetY = 0f

    // Pre-allocated drawing tools (zero allocations in onDraw for 120/144Hz fluidity)
    private val tempRect = RectF()
    private val slotRect = RectF()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val gridPaint = Paint().apply {
        color = 0x22FAFAFA
        strokeWidth = 1f
    }
    private val selectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = COLOR_ACTIVE
        strokeWidth = 2f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
    }

    fun setLayoutConfig(config: HudLayoutConfig) {
        releaseAllInputs()
        controls.clear()
        controls.addAll(config.controls)
        globalOpacity = config.globalOpacity.coerceIn(0.15f, 1.0f)
        selectedControlId = null
        invalidate()
    }

    fun exportLayoutConfig(preset: id.velx.game.model.GamePreset): HudLayoutConfig =
        HudLayoutConfig(
            preset = preset,
            globalOpacity = globalOpacity,
            controls = controls.toList()
        )

    fun setSensitivityConfig(config: SensitivityConfig) {
        if (sensitivity.lookMode != config.lookMode) {
            releaseCameraPointer()
        }
        sensitivity = config
    }

    fun setDesktopSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            desktopWidth = width
            desktopHeight = height
        }
    }

    fun getSelectedControl(): HudControl? =
        selectedControlId?.let { id -> controls.firstOrNull { it.id == id } }

    fun getGlobalOpacity(): Float = globalOpacity

    fun updateGlobalOpacity(opacity: Float) {
        globalOpacity = opacity.coerceIn(0.15f, 1.0f)
        invalidate()
    }

    fun updateSelectedSize(sizeDp: Float) {
        val idx = controls.indexOfFirst { it.id == selectedControlId }
        if (idx < 0) return
        val clamped = sizeDp.coerceIn(28f, 160f)
        controls[idx] = controls[idx].copy(sizeDp = clamped)
        invalidate()
    }

    fun updateSelectedOpacity(opacity: Float) {
        val idx = controls.indexOfFirst { it.id == selectedControlId }
        if (idx < 0) return
        controls[idx] = controls[idx].copy(opacity = opacity.coerceIn(0.15f, 1.0f))
        invalidate()
    }

    fun addControl(control: HudControl) {
        controls.add(control)
        if (editMode) {
            selectedControlId = control.id
            editorListener?.onControlSelected(control)
        }
        invalidate()
    }

    fun deleteSelectedControl(): Boolean {
        val id = selectedControlId ?: return false
        val idx = controls.indexOfFirst { it.id == id }
        if (idx < 0) return false
        controls.removeAt(idx)
        selectedControlId = null
        editorListener?.onControlSelected(null)
        invalidate()
        return true
    }

    fun releaseAllInputs() {
        // Release joystick WASD keys
        setJoyKey(KeyScancodeCatalog.SC_W, false, joyW) { joyW = false }
        setJoyKey(KeyScancodeCatalog.SC_A, false, joyA) { joyA = false }
        setJoyKey(KeyScancodeCatalog.SC_S, false, joyS) { joyS = false }
        setJoyKey(KeyScancodeCatalog.SC_D, false, joyD) { joyD = false }
        joyPointerId = MotionEvent.INVALID_POINTER_ID
        joyControlId = null
        joyKnobOffsetX = 0f
        joyKnobOffsetY = 0f

        // Release all active held & toggled buttons
        val activeIds = (pressedButtonIds + toggledActiveIds).toList()
        for (id in activeIds) {
            controls.firstOrNull { it.id == id }?.let { dispatchControlAction(it, pressed = false) }
        }
        pressedButtonIds.clear()
        toggledActiveIds.clear()
        pointerToControlId.clear()

        releaseCameraPointer()
        invalidate()
    }

    private fun releaseCameraPointer() {
        if (robloxRmbHeld) {
            robloxRmbHeld = false
            inputListener?.onMouseRelative(0f, 0f, NativeRdpBridge.PTR_FLAGS_BUTTON2)
        }
        cameraPointerId = MotionEvent.INVALID_POINTER_ID
        cameraMoved = false
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (editMode) {
            drawEditorGrid(canvas, w, h)
        }

        for (control in controls) {
            val alpha = ((control.opacity * globalOpacity).coerceIn(0.10f, 1.0f) * 255f).toInt()
            when (control.controlType) {
                ControlType.JOYSTICK -> drawJoystick(canvas, control, w, h, alpha)
                ControlType.BUTTON -> drawButton(canvas, control, w, h, alpha)
                ControlType.HOTBAR -> drawHotbar(canvas, control, w, h, alpha)
            }
            if (editMode && control.id == selectedControlId) {
                computeControlBounds(control, w, h, tempRect)
                tempRect.inset(-4f * density, -4f * density)
                canvas.drawRoundRect(tempRect, 6f * density, 6f * density, selectPaint)
            }
        }
    }

    private fun drawEditorGrid(canvas: Canvas, w: Float, h: Float) {
        val step = 32f * density
        var x = step
        while (x < w) {
            canvas.drawLine(x, 0f, x, h, gridPaint)
            x += step
        }
        var y = step
        while (y < h) {
            canvas.drawLine(0f, y, w, y, gridPaint)
            y += step
        }
    }

    private fun drawJoystick(canvas: Canvas, control: HudControl, w: Float, h: Float, alpha: Int) {
        val cx = control.xFraction * w
        val cy = control.yFraction * h
        val radius = (control.sizeDp * density) * 0.5f
        val isActive = joyControlId == control.id

        fillPaint.color = COLOR_SURFACE
        fillPaint.alpha = (alpha * 0.55f).toInt()
        canvas.drawCircle(cx, cy, radius, fillPaint)

        strokePaint.color = if (isActive) COLOR_ACTIVE else COLOR_BORDER
        strokePaint.alpha = alpha
        canvas.drawCircle(cx, cy, radius, strokePaint)

        // Cardinal tick guides (W/A/S/D)
        textPaint.color = COLOR_TEXT_MUTED
        textPaint.alpha = (alpha * 0.75f).toInt()
        textPaint.textSize = (radius * 0.19f).coerceIn(9f * density, 13f * density)
        val inset = radius * 0.74f
        val dyOffset = (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText("W", cx, cy - inset - dyOffset, textPaint)
        canvas.drawText("S", cx, cy + inset - dyOffset, textPaint)
        canvas.drawText("A", cx - inset, cy - dyOffset, textPaint)
        canvas.drawText("D", cx + inset, cy - dyOffset, textPaint)

        // Inner thumb knob
        val knobR = radius * 0.34f
        val kx = cx + if (isActive) joyKnobOffsetX else 0f
        val ky = cy + if (isActive) joyKnobOffsetY else 0f
        fillPaint.color = if (isActive) COLOR_WHITE else COLOR_SURFACE_ALT
        fillPaint.alpha = (alpha * 0.9f).toInt()
        canvas.drawCircle(kx, ky, knobR, fillPaint)

        strokePaint.color = if (isActive) COLOR_ACTIVE else COLOR_TEXT_MUTED
        strokePaint.alpha = alpha
        canvas.drawCircle(kx, ky, knobR, strokePaint)
    }

    private fun drawButton(canvas: Canvas, control: HudControl, w: Float, h: Float, alpha: Int) {
        computeControlBounds(control, w, h, tempRect)
        val isPressed = pressedButtonIds.contains(control.id)
        val isToggled = toggledActiveIds.contains(control.id)
        val corner = 6f * density

        fillPaint.color = when {
            isPressed -> COLOR_WHITE
            isToggled -> COLOR_ACTIVE
            else -> COLOR_SURFACE
        }
        fillPaint.alpha = when {
            isPressed || isToggled -> (alpha * 0.88f).toInt()
            else -> (alpha * 0.65f).toInt()
        }
        canvas.drawRoundRect(tempRect, corner, corner, fillPaint)

        strokePaint.color = when {
            isPressed -> COLOR_WHITE
            isToggled -> COLOR_ACTIVE
            else -> COLOR_BORDER
        }
        strokePaint.alpha = alpha
        canvas.drawRoundRect(tempRect, corner, corner, strokePaint)

        textPaint.color = if (isPressed || isToggled) COLOR_BLACK else COLOR_TEXT_PRIMARY
        textPaint.alpha = alpha
        val baseTextSize = (tempRect.height() * 0.30f).coerceIn(10f * density, 16f * density)
        textPaint.textSize = if (control.label.length > 3) baseTextSize * 0.82f else baseTextSize
        val textY = tempRect.centerY() - (textPaint.descent() + textPaint.ascent()) * 0.5f
        canvas.drawText(control.label, tempRect.centerX(), textY, textPaint)

        // Small toggle dot indicator on top-right corner of toggleable buttons
        if (control.triggerMode == TriggerMode.TOGGLE) {
            fillPaint.color = if (isToggled) COLOR_BLACK else COLOR_ACTIVE
            fillPaint.alpha = alpha
            canvas.drawCircle(
                tempRect.right - 6f * density,
                tempRect.top + 6f * density,
                2.5f * density,
                fillPaint
            )
        }
    }

    private fun drawHotbar(canvas: Canvas, control: HudControl, w: Float, h: Float, alpha: Int) {
        computeControlBounds(control, w, h, tempRect)
        val slotW = tempRect.width() / 9f
        val corner = 4f * density

        fillPaint.color = COLOR_SURFACE
        fillPaint.alpha = (alpha * 0.72f).toInt()
        canvas.drawRoundRect(tempRect, corner, corner, fillPaint)

        strokePaint.color = COLOR_BORDER
        strokePaint.alpha = alpha
        canvas.drawRoundRect(tempRect, corner, corner, strokePaint)

        textPaint.textSize = (tempRect.height() * 0.38f).coerceIn(10f * density, 15f * density)
        val dyOffset = (textPaint.descent() + textPaint.ascent()) * 0.5f

        for (i in 0 until 9) {
            val left = tempRect.left + i * slotW
            slotRect.set(left, tempRect.top, left + slotW, tempRect.bottom)

            if (i == activeHotbarSlot) {
                fillPaint.color = COLOR_WHITE
                fillPaint.alpha = (alpha * 0.9f).toInt()
                canvas.drawRect(slotRect.left + 1f, slotRect.top + 1f, slotRect.right - 1f, slotRect.bottom - 1f, fillPaint)
            } else if (i > 0) {
                strokePaint.color = COLOR_BORDER
                strokePaint.alpha = (alpha * 0.8f).toInt()
                canvas.drawLine(left, tempRect.top, left, tempRect.bottom, strokePaint)
            }

            textPaint.color = if (i == activeHotbarSlot) COLOR_BLACK else COLOR_TEXT_PRIMARY
            textPaint.alpha = alpha
            canvas.drawText((i + 1).toString(), slotRect.centerX(), slotRect.centerY() - dyOffset, textPaint)
        }
    }

    private fun computeControlBounds(control: HudControl, w: Float, h: Float, out: RectF) {
        val cx = control.xFraction * w
        val cy = control.yFraction * h
        val sizePx = control.sizeDp * density
        when (control.controlType) {
            ControlType.JOYSTICK, ControlType.BUTTON -> {
                val half = sizePx * 0.5f
                out.set(cx - half, cy - half, cx + half, cy + half)
            }
            ControlType.HOTBAR -> {
                val slotPx = sizePx.coerceIn(24f * density, 48f * density)
                val totalW = slotPx * 9f
                out.set(cx - totalW * 0.5f, cy - slotPx * 0.5f, cx + totalW * 0.5f, cy + slotPx * 0.5f)
            }
        }
    }

    private fun hitTestControl(x: Float, y: Float): HudControl? {
        val w = width.toFloat()
        val h = height.toFloat()
        // Reverse order so top-drawn controls receive hits first
        for (i in controls.lastIndex downTo 0) {
            val c = controls[i]
            computeControlBounds(c, w, h, tempRect)
            if (c.controlType == ControlType.JOYSTICK) {
                val r = tempRect.width() * 0.5f
                if (hypot(x - tempRect.centerX(), y - tempRect.centerY()) <= r * 1.15f) {
                    return c
                }
            } else {
                // Slight padding for comfortable thumb hits
                tempRect.inset(-4f * density, -4f * density)
                if (tempRect.contains(x, y)) return c
            }
        }
        return null
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        return if (editMode) handleEditTouch(event) else handlePlayTouch(event)
    }

    // --- Live Edit HUD Touch Handling ---

    private fun handleEditTouch(event: MotionEvent): Boolean {
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        val action = event.actionMasked
        val idx = event.actionIndex
        val pointerId = event.getPointerId(idx)

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.getX(idx)
                val y = event.getY(idx)
                val hit = hitTestControl(x, y)
                if (hit != null) {
                    selectedControlId = hit.id
                    draggingEditPointerId = pointerId
                    dragOffsetX = (hit.xFraction * w) - x
                    dragOffsetY = (hit.yFraction * h) - y
                    editorListener?.onControlSelected(hit)
                } else {
                    selectedControlId = null
                    draggingEditPointerId = MotionEvent.INVALID_POINTER_ID
                    editorListener?.onControlSelected(null)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (draggingEditPointerId != MotionEvent.INVALID_POINTER_ID) {
                    val pIdx = event.findPointerIndex(draggingEditPointerId)
                    if (pIdx >= 0) {
                        val cIdx = controls.indexOfFirst { it.id == selectedControlId }
                        if (cIdx >= 0) {
                            val newX = ((event.getX(pIdx) + dragOffsetX) / w).coerceIn(0.03f, 0.97f)
                            val newY = ((event.getY(pIdx) + dragOffsetY) / h).coerceIn(0.05f, 0.95f)
                            controls[cIdx] = controls[cIdx].copy(xFraction = newX, yFraction = newY)
                            invalidate()
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                draggingEditPointerId = MotionEvent.INVALID_POINTER_ID
                return true
            }
        }
        return true
    }

    // --- Gameplay Multi-Touch Handling ---

    private fun handlePlayTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val actionIdx = event.actionIndex
        val pointerId = event.getPointerId(actionIdx)

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(actionIdx)
                val y = event.getY(actionIdx)
                val hit = hitTestControl(x, y)

                if (hit != null) {
                    when (hit.controlType) {
                        ControlType.JOYSTICK -> {
                            if (joyPointerId == MotionEvent.INVALID_POINTER_ID) {
                                joyPointerId = pointerId
                                joyControlId = hit.id
                                updateJoystick(hit, x, y)
                            }
                        }
                        ControlType.HOTBAR -> {
                            handleHotbarTouch(hit, x)
                            pointerToControlId[pointerId] = hit.id
                        }
                        ControlType.BUTTON -> {
                            pointerToControlId[pointerId] = hit.id
                            handleButtonDown(hit)
                        }
                    }
                } else if (cameraPointerId == MotionEvent.INVALID_POINTER_ID) {
                    // Open screen area -> Camera Look / Cursor Mode
                    cameraPointerId = pointerId
                    cameraLastX = x
                    cameraLastY = y
                    cameraDownX = x
                    cameraDownY = y
                    cameraMoved = false

                    if (sensitivity.lookMode == LookMode.CURSOR_MODE) {
                        val (dx, dy) = mapViewToDesktop(x, y)
                        inputListener?.onMouseAbsolute(dx, dy, NativeRdpBridge.PTR_FLAGS_MOVE)
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                var needsRedraw = false
                for (i in 0 until event.pointerCount) {
                    val pid = event.getPointerId(i)
                    val x = event.getX(i)
                    val y = event.getY(i)

                    if (pid == joyPointerId) {
                        val joy = controls.firstOrNull { it.id == joyControlId }
                        if (joy != null) {
                            updateJoystick(joy, x, y)
                            needsRedraw = true
                        }
                    } else if (pid == cameraPointerId) {
                        handleCameraMove(x, y)
                    }
                }
                if (needsRedraw) invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                handlePointerRelease(pointerId, event.getX(actionIdx), event.getY(actionIdx), cancelled = false)
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                releaseAllInputs()
                return true
            }
        }
        return true
    }

    private fun handlePointerRelease(pointerId: Int, x: Float, y: Float, cancelled: Boolean) {
        if (pointerId == joyPointerId) {
            joyPointerId = MotionEvent.INVALID_POINTER_ID
            joyControlId = null
            joyKnobOffsetX = 0f
            joyKnobOffsetY = 0f
            setJoyKey(KeyScancodeCatalog.SC_W, false, joyW) { joyW = false }
            setJoyKey(KeyScancodeCatalog.SC_A, false, joyA) { joyA = false }
            setJoyKey(KeyScancodeCatalog.SC_S, false, joyS) { joyS = false }
            setJoyKey(KeyScancodeCatalog.SC_D, false, joyD) { joyD = false }
            return
        }

        val controlId = pointerToControlId.remove(pointerId)
        if (controlId != null) {
            val control = controls.firstOrNull { it.id == controlId }
            if (control != null && control.controlType == ControlType.BUTTON) {
                handleButtonUp(control)
            }
            return
        }

        if (pointerId == cameraPointerId) {
            if (!cancelled) {
                when (sensitivity.lookMode) {
                    LookMode.CURSOR_MODE -> {
                        if (!cameraMoved) {
                            // Crisp tap = Left Click at exact touch coordinate
                            val (dx, dy) = mapViewToDesktop(x, y)
                            inputListener?.onMouseAbsolute(
                                dx,
                                dy,
                                NativeRdpBridge.PTR_FLAGS_DOWN or NativeRdpBridge.PTR_FLAGS_BUTTON1
                            )
                            inputListener?.onMouseAbsolute(dx, dy, NativeRdpBridge.PTR_FLAGS_BUTTON1)
                        }
                    }
                    LookMode.ROBLOX_RMB_LOOK -> {
                        if (robloxRmbHeld) {
                            robloxRmbHeld = false
                            inputListener?.onMouseRelative(0f, 0f, NativeRdpBridge.PTR_FLAGS_BUTTON2)
                        } else if (!cameraMoved) {
                            // Quick tap on right area performs LMB click
                            inputListener?.onMouseRelative(
                                0f,
                                0f,
                                NativeRdpBridge.PTR_FLAGS_DOWN or NativeRdpBridge.PTR_FLAGS_BUTTON1
                            )
                            inputListener?.onMouseRelative(0f, 0f, NativeRdpBridge.PTR_FLAGS_BUTTON1)
                        }
                    }
                    LookMode.FREE_LOOK -> Unit
                }
            } else {
                releaseCameraPointer()
            }
            cameraPointerId = MotionEvent.INVALID_POINTER_ID
            cameraMoved = false
        }
    }

    private fun handleCameraMove(x: Float, y: Float) {
        val rawDx = x - cameraLastX
        val rawDy = y - cameraLastY
        cameraLastX = x
        cameraLastY = y

        val totalDist = hypot(x - cameraDownX, y - cameraDownY)
        if (!cameraMoved && totalDist > 6f * density) {
            cameraMoved = true
            if (sensitivity.lookMode == LookMode.ROBLOX_RMB_LOOK && !robloxRmbHeld) {
                robloxRmbHeld = true
                inputListener?.onMouseRelative(
                    0f,
                    0f,
                    NativeRdpBridge.PTR_FLAGS_DOWN or NativeRdpBridge.PTR_FLAGS_BUTTON2
                )
            }
        }

        when (sensitivity.lookMode) {
            LookMode.FREE_LOOK, LookMode.ROBLOX_RMB_LOOK -> {
                if (rawDx != 0f || rawDy != 0f) {
                    // Base scale normalized to screen density so 1.0x feels consistent across phones
                    val baseScale = 1.45f / density.coerceAtLeast(1f)
                    val scaledDx = rawDx * baseScale * sensitivity.sensX
                    val scaledDy = rawDy * baseScale * sensitivity.sensY
                    inputListener?.onMouseRelative(scaledDx, scaledDy, 0)
                }
            }
            LookMode.CURSOR_MODE -> {
                val (dx, dy) = mapViewToDesktop(x, y)
                inputListener?.onMouseAbsolute(dx, dy, NativeRdpBridge.PTR_FLAGS_MOVE)
            }
        }
    }

    private fun mapViewToDesktop(x: Float, y: Float): Pair<Int, Int> {
        val vw = width.coerceAtLeast(1).toFloat()
        val vh = height.coerceAtLeast(1).toFloat()
        val dx = ((x / vw) * desktopWidth).toInt().coerceIn(0, desktopWidth - 1)
        val dy = ((y / vh) * desktopHeight).toInt().coerceIn(0, desktopHeight - 1)
        return dx to dy
    }

    private fun updateJoystick(joy: HudControl, touchX: Float, touchY: Float) {
        val cx = joy.xFraction * width
        val cy = joy.yFraction * height
        val radius = (joy.sizeDp * density) * 0.5f
        val dx = touchX - cx
        val dy = touchY - cy
        val dist = hypot(dx, dy)
        val maxTravel = radius * 0.78f

        if (dist > maxTravel && dist > 0f) {
            val scale = maxTravel / dist
            joyKnobOffsetX = dx * scale
            joyKnobOffsetY = dy * scale
        } else {
            joyKnobOffsetX = dx
            joyKnobOffsetY = dy
        }

        val normX = (joyKnobOffsetX / maxTravel).coerceIn(-1f, 1f)
        val normY = (joyKnobOffsetY / maxTravel).coerceIn(-1f, 1f)
        val deadzone = 0.24f

        val wantW = normY < -deadzone
        val wantS = normY > deadzone
        val wantA = normX < -deadzone
        val wantD = normX > deadzone

        setJoyKey(KeyScancodeCatalog.SC_W, wantW, joyW) { joyW = wantW }
        setJoyKey(KeyScancodeCatalog.SC_S, wantS, joyS) { joyS = wantS }
        setJoyKey(KeyScancodeCatalog.SC_A, wantA, joyA) { joyA = wantA }
        setJoyKey(KeyScancodeCatalog.SC_D, wantD, joyD) { joyD = wantD }
    }

    private inline fun setJoyKey(scancode: Int, want: Boolean, current: Boolean, update: () -> Unit) {
        if (want != current) {
            update()
            inputListener?.onKeyEvent(scancode, false, want)
        }
    }

    private fun handleHotbarTouch(hotbar: HudControl, x: Float) {
        computeControlBounds(hotbar, width.toFloat(), height.toFloat(), tempRect)
        val rel = ((x - tempRect.left) / tempRect.width()).coerceIn(0f, 0.999f)
        val slot = min(8, (rel * 9f).toInt())
        activeHotbarSlot = slot
        val scancode = KeyScancodeCatalog.SC_1 + slot
        inputListener?.onKeyEvent(scancode, false, true)
        inputListener?.onKeyEvent(scancode, false, false)
    }

    private fun handleButtonDown(control: HudControl) {
        if (control.actionKind == ActionKind.MOUSE_SCROLL_UP || control.actionKind == ActionKind.MOUSE_SCROLL_DOWN) {
            pressedButtonIds.add(control.id)
            val delta = if (control.actionKind == ActionKind.MOUSE_SCROLL_UP) 120 else -120
            inputListener?.onMouseWheel(delta)
            return
        }

        if (control.triggerMode == TriggerMode.TOGGLE) {
            val nowActive = if (toggledActiveIds.contains(control.id)) {
                toggledActiveIds.remove(control.id)
                false
            } else {
                toggledActiveIds.add(control.id)
                true
            }
            dispatchControlAction(control, pressed = nowActive)
        } else {
            if (pressedButtonIds.add(control.id)) {
                dispatchControlAction(control, pressed = true)
            }
        }
    }

    private fun handleButtonUp(control: HudControl) {
        if (control.actionKind == ActionKind.MOUSE_SCROLL_UP || control.actionKind == ActionKind.MOUSE_SCROLL_DOWN) {
            pressedButtonIds.remove(control.id)
            return
        }
        if (control.triggerMode == TriggerMode.HOLD) {
            if (pressedButtonIds.remove(control.id)) {
                dispatchControlAction(control, pressed = false)
            }
        }
    }

    private fun dispatchControlAction(control: HudControl, pressed: Boolean) {
        when (control.actionKind) {
            ActionKind.KEY -> inputListener?.onKeyEvent(control.scancode, control.extended, pressed)
            ActionKind.MOUSE_LMB -> {
                val flags = if (pressed) {
                    NativeRdpBridge.PTR_FLAGS_DOWN or NativeRdpBridge.PTR_FLAGS_BUTTON1
                } else {
                    NativeRdpBridge.PTR_FLAGS_BUTTON1
                }
                inputListener?.onMouseRelative(0f, 0f, flags)
            }
            ActionKind.MOUSE_RMB -> {
                val flags = if (pressed) {
                    NativeRdpBridge.PTR_FLAGS_DOWN or NativeRdpBridge.PTR_FLAGS_BUTTON2
                } else {
                    NativeRdpBridge.PTR_FLAGS_BUTTON2
                }
                inputListener?.onMouseRelative(0f, 0f, flags)
            }
            ActionKind.MOUSE_MMB -> {
                val flags = if (pressed) {
                    NativeRdpBridge.PTR_FLAGS_DOWN or NativeRdpBridge.PTR_FLAGS_BUTTON3
                } else {
                    NativeRdpBridge.PTR_FLAGS_BUTTON3
                }
                inputListener?.onMouseRelative(0f, 0f, flags)
            }
            ActionKind.MOUSE_SCROLL_UP -> if (pressed) inputListener?.onMouseWheel(120)
            ActionKind.MOUSE_SCROLL_DOWN -> if (pressed) inputListener?.onMouseWheel(-120)
        }
    }

    companion object {
        private const val COLOR_SURFACE = 0xFF121215.toInt()
        private const val COLOR_SURFACE_ALT = 0xFF1E1E24.toInt()
        private const val COLOR_BORDER = 0xFF3F3F46.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFFAFAFA.toInt()
        private const val COLOR_TEXT_MUTED = 0xFFA1A1AA.toInt()
        private const val COLOR_WHITE = 0xFFFFFFFF.toInt()
        private const val COLOR_BLACK = 0xFF09090B.toInt()
        private const val COLOR_ACTIVE = 0xFF22C55E.toInt()
    }
}
