package com.shottimer.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

class ShotTimerService : AccessibilityService() {

    enum class ShotPreset(
        val key: String,
        val overlayLabel: String,
        val displayName: String,
        val defaultMs: Long
    ) {
        THREE_PT("preset_3pt_ms", "3PT", "3PT", 520L),
        MID("preset_mid_ms", "Mid", "Mid", 450L),
        FREE_THROW("preset_ft_ms", "Free Throw", "Free Throw", 600L);

        companion object {
            fun fromKey(key: String?): ShotPreset =
                entries.firstOrNull { it.key == key } ?: MID
        }
    }

    companion object {
        const val PREFS_NAME = "shot_timer_prefs"
        const val KEY_DURATION_MS = "duration_ms"
        const val KEY_ACTIVE_PRESET = "active_preset"
        const val KEY_IS_HOLD_MODE = "is_hold_mode"
        const val KEY_TARGET_X = "target_x"
        const val KEY_TARGET_Y = "target_y"
        const val KEY_BAR_X = "bar_x"
        const val KEY_BAR_Y = "bar_y"

        @Volatile
        var instance: ShotTimerService? = null
            private set

        fun readPresetDuration(prefs: SharedPreferences, preset: ShotPreset): Long {
            val fallback = if (preset == ShotPreset.MID) {
                prefs.getLong(KEY_DURATION_MS, preset.defaultMs)
            } else {
                preset.defaultMs
            }
            return prefs.getLong(preset.key, fallback).coerceIn(20L, 5000L)
        }
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var windowManager: WindowManager

    private var controlView: LinearLayout? = null
    private var targetView: FrameLayout? = null
    private lateinit var controlParams: WindowManager.LayoutParams
    private lateinit var targetParams: WindowManager.LayoutParams

    private var msText: TextView? = null
    private var modeBtn: Button? = null
    private var lockBtn: Button? = null
    private var shootBtn: Button? = null
    private val presetButtons = mutableMapOf<ShotPreset, Button>()

    private val presetDurations = mutableMapOf<ShotPreset, Long>()
    private var activePreset = ShotPreset.MID
    private var durationMs = 450L
    private var isHoldMode = true
    private var isTargetLocked = false
    private var isFiring = false

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        loadPresetsFromPrefs()
        isHoldMode = prefs.getBoolean(KEY_IS_HOLD_MODE, true)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        instance = this
        showOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Unused — gesture-only service
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        hideOverlay()
        instance = null
        super.onDestroy()
    }

    fun toggleOverlay() {
        if (controlView != null) {
            hideOverlay()
        } else {
            showOverlay()
        }
    }

    fun syncFromPrefs() {
        loadPresetsFromPrefs()
        msText?.text = "$durationMs ms"
        updatePresetButtons()
    }

    fun selectPreset(preset: ShotPreset) {
        activePreset = preset
        durationMs = presetDurations[preset] ?: preset.defaultMs
        prefs.edit()
            .putString(KEY_ACTIVE_PRESET, preset.key)
            .putLong(KEY_DURATION_MS, durationMs)
            .apply()
        msText?.text = "$durationMs ms"
        updatePresetButtons()
    }

    fun applyDuration(ms: Long) {
        durationMs = ms.coerceIn(20L, 5000L)
        presetDurations[activePreset] = durationMs
        prefs.edit()
            .putLong(activePreset.key, durationMs)
            .putLong(KEY_DURATION_MS, durationMs)
            .apply()
        msText?.text = "$durationMs ms"
    }

    fun resetPositions() {
        val tx = dp(180)
        val ty = dp(180)
        val bx = dp(24)
        val by = dp(48)
        prefs.edit()
            .putInt(KEY_TARGET_X, tx)
            .putInt(KEY_TARGET_Y, ty)
            .putInt(KEY_BAR_X, bx)
            .putInt(KEY_BAR_Y, by)
            .apply()

        targetView?.let { tv ->
            targetParams.x = tx
            targetParams.y = ty
            safeUpdateLayout(tv, targetParams)
        }
        controlView?.let { cv ->
            controlParams.x = bx
            controlParams.y = by
            safeUpdateLayout(cv, controlParams)
        }
    }

    private fun loadPresetsFromPrefs() {
        activePreset = ShotPreset.fromKey(prefs.getString(KEY_ACTIVE_PRESET, null))
        for (preset in ShotPreset.entries) {
            presetDurations[preset] = readPresetDuration(prefs, preset)
        }
        durationMs = presetDurations[activePreset] ?: activePreset.defaultMs
    }

    private fun showOverlay() {
        if (controlView != null) return

        val tx = prefs.getInt(KEY_TARGET_X, dp(180))
        val ty = prefs.getInt(KEY_TARGET_Y, dp(180))
        val bx = prefs.getInt(KEY_BAR_X, dp(24))
        val by = prefs.getInt(KEY_BAR_Y, dp(48))

        // 1. Target crosshair placed over the game's Shoot button
        isTargetLocked = false
        val targetSize = dp(54)
        targetParams = makeOverlayParams(targetSize, targetSize, tx, ty, touchable = true)

        val target = FrameLayout(this).apply {
            addView(
                TextView(this@ShotTimerService).apply {
                    text = "+"
                    textSize = 22f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                },
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }
        target.setOnTouchListener(
            makeDragListener(
                target,
                targetParams,
                onSave = { x, y ->
                    prefs.edit().putInt(KEY_TARGET_X, x).putInt(KEY_TARGET_Y, y).apply()
                },
                canDrag = { !isTargetLocked }
            )
        )
        targetView = target
        updateTargetAppearance()

        // 2. Compact floating control bar
        controlParams = makeOverlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            bx,
            by,
            touchable = true
        )

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC111827"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
        }

        // Top row: drag handle, mode toggle, current ms, lock toggle, hide button
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dragHandle = TextView(this).apply {
            text = "⋮⋮"
            textSize = 16f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(dp(6), dp(2), dp(8), dp(2))
        }
        dragHandle.setOnTouchListener(
            makeDragListener(
                bar,
                controlParams,
                onSave = { x, y ->
                    prefs.edit().putInt(KEY_BAR_X, x).putInt(KEY_BAR_Y, y).apply()
                }
            )
        )
        topRow.addView(dragHandle)

        modeBtn = makeSmallButton(if (isHoldMode) "HOLD" else "TAP", "#2563EB") {
            isHoldMode = !isHoldMode
            prefs.edit().putBoolean(KEY_IS_HOLD_MODE, isHoldMode).apply()
            modeBtn?.text = if (isHoldMode) "HOLD" else "TAP"
        }
        topRow.addView(modeBtn, smallLp(4))

        msText = TextView(this).apply {
            text = "$durationMs ms"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(6), 0, dp(6), 0)
        }
        topRow.addView(msText)

        lockBtn = makeSmallButton("LOCK", "#D97706") {
            toggleTargetLock()
        }
        topRow.addView(lockBtn, smallLp(4))

        val closeBtn = makeSmallButton("×", "#4B5563") {
            hideOverlay()
        }
        topRow.addView(closeBtn, smallLp(0))

        bar.addView(
            topRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        )

        // Preset row: 3PT, Mid, Free Throw
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        presetButtons.clear()
        val presets = ShotPreset.entries
        for ((index, preset) in presets.withIndex()) {
            val endMargin = if (index < presets.lastIndex) 4 else 0
            val btn = makeSmallButton(preset.overlayLabel, "#374151") {
                selectPreset(preset)
            }.apply {
                setPadding(dp(10), dp(6), dp(10), dp(6))
            }
            presetButtons[preset] = btn
            presetRow.addView(btn, smallLp(endMargin))
        }
        updatePresetButtons()

        bar.addView(
            presetRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        )

        // Bottom row: -10, -1, +1, +10, SHOOT
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val steps = listOf("-10" to -10L, "-1" to -1L, "+1" to 1L, "+10" to 10L)
        for ((label, delta) in steps) {
            bottomRow.addView(
                makeSmallButton(label, "#374151") { applyDuration(durationMs + delta) },
                smallLp(4)
            )
        }

        shootBtn = makeSmallButton("SHOOT", "#16A34A") {
            fireShot()
        }.apply {
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setTypeface(null, Typeface.BOLD)
        }
        bottomRow.addView(shootBtn, smallLp(0))

        bar.addView(bottomRow)
        controlView = bar

        windowManager.addView(target, targetParams)
        windowManager.addView(bar, controlParams)
    }

    private fun hideOverlay() {
        targetView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        controlView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        targetView = null
        controlView = null
        msText = null
        modeBtn = null
        lockBtn = null
        shootBtn = null
        presetButtons.clear()
    }

    private fun updatePresetButtons() {
        for (preset in ShotPreset.entries) {
            val btn = presetButtons[preset] ?: continue
            val isSelected = preset == activePreset
            btn.setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isSelected) "#7C3AED" else "#374151"))
                cornerRadius = dp(6).toFloat()
                if (isSelected) {
                    setStroke(dp(1), Color.parseColor("#C4B5FD"))
                }
            }
        }
    }

    private fun toggleTargetLock() {
        val tv = targetView ?: return
        isTargetLocked = !isTargetLocked

        targetParams.flags = if (isTargetLocked) {
            targetParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            targetParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }

        updateTargetAppearance()
        safeUpdateLayout(tv, targetParams)
        lockBtn?.text = if (isTargetLocked) "MOVE" else "LOCK"
    }

    private fun updateTargetAppearance() {
        val tv = targetView ?: return
        tv.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (isTargetLocked) {
                setColor(Color.parseColor("#1AEF4444"))
                setStroke(dp(2), Color.parseColor("#99EF4444"))
            } else {
                setColor(Color.parseColor("#4422C55E"))
                setStroke(dp(2), Color.parseColor("#22C55E"))
            }
        }
    }

    private fun fireShot() {
        val tv = targetView ?: return
        if (isFiring) return

        val loc = IntArray(2)
        tv.getLocationOnScreen(loc)
        val cx = (loc[0] + tv.width / 2f).coerceAtLeast(1f)
        val cy = (loc[1] + tv.height / 2f).coerceAtLeast(1f)

        val gesture = if (isHoldMode) {
            val path = Path().apply { moveTo(cx, cy) }
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
        } else {
            val tapMs = 20L
            val secondTapStart = durationMs.coerceAtLeast(tapMs + 20L)
            val path1 = Path().apply { moveTo(cx, cy) }
            val path2 = Path().apply { moveTo(cx, cy) }
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path1, 0L, tapMs))
                .addStroke(GestureDescription.StrokeDescription(path2, secondTapStart, tapMs))
                .build()
        }

        isFiring = true
        setShootButtonColor("#D97706")

        // Called from onClick (after finger lifts off SHOOT) to avoid multi-touch conflicts
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    isFiring = false
                    setShootButtonColor("#16A34A")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    isFiring = false
                    setShootButtonColor("#16A34A")
                }
            },
            null
        )

        if (!accepted) {
            isFiring = false
            setShootButtonColor("#16A34A")
        }
    }

    private fun setShootButtonColor(hexColor: String) {
        shootBtn?.background = GradientDrawable().apply {
            setColor(Color.parseColor(hexColor))
            cornerRadius = dp(6).toFloat()
        }
    }

    private fun makeOverlayParams(
        width: Int,
        height: Int,
        x: Int,
        y: Int,
        touchable: Boolean
    ): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun makeDragListener(
        view: View,
        params: WindowManager.LayoutParams,
        onSave: (Int, Int) -> Unit,
        canDrag: () -> Boolean = { true }
    ): View.OnTouchListener {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        return View.OnTouchListener { _, event ->
            if (!canDrag()) return@OnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (event.rawX - touchX).toInt()
                    params.y = startY + (event.rawY - touchY).toInt()
                    safeUpdateLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    onSave(params.x, params.y)
                    true
                }
                else -> false
            }
        }
    }

    private fun safeUpdateLayout(view: View, params: WindowManager.LayoutParams) {
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    private fun makeSmallButton(label: String, hexColor: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            isSingleLine = true
            maxLines = 1
            setTextColor(Color.WHITE)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexColor))
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener { onClick() }
        }

    private fun smallLp(endDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = dp(endDp)
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}
