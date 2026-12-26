package com.shottimer.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class ShotTimerService : AccessibilityService() {

    enum class ShotPreset(
        val key: String,
        val overlayLabel: String,
        val displayName: String,
        val defaultMs: Long
    ) {
        THREE_PT("preset_3pt_ms", "3PT", "3PT", 480L),
        MID("preset_mid_ms", "Mid", "Mid", 480L),
        FREE_THROW("preset_ft_ms", "Free Throw", "Free Throw", 480L);

        companion object {
            fun fromKey(key: String?): ShotPreset =
                entries.firstOrNull { it.key == key } ?: MID
        }
    }

    data class TargetCircle(val cx: Float, val cy: Float, val radius: Float)

    companion object {
        const val PREFS_NAME = "shot_timer_prefs"
        const val KEY_DURATION_MS = "duration_ms"
        const val KEY_ACTIVE_PRESET = "active_preset"
        const val KEY_IS_HOLD_MODE = "is_hold_mode"
        const val KEY_TARGET_X = "target_x"
        const val KEY_TARGET_Y = "target_y"
        const val KEY_TARGET_SIZE_DP = "target_size_dp"
        const val KEY_BAR_X = "bar_x"
        const val KEY_BAR_Y = "bar_y"

        const val DEFAULT_TARGET_SIZE_DP = 96
        const val MIN_TARGET_SIZE_DP = 56
        const val MAX_TARGET_SIZE_DP = 160

        private const val PRE_DISPATCH_DELAY_MS = 55L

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

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var windowManager: WindowManager

    private var controlView: LinearLayout? = null
    private var targetView: TargetRingView? = null
    private lateinit var controlParams: WindowManager.LayoutParams
    private lateinit var targetParams: WindowManager.LayoutParams

    private var msText: TextView? = null
    private var autoBadge: TextView? = null
    private var modeBtn: Button? = null
    private var lockBtn: Button? = null
    private var sizeDownBtn: Button? = null
    private var sizeUpBtn: Button? = null
    private var shootBtn: Button? = null
    private val presetButtons = mutableMapOf<ShotPreset, Button>()

    private val presetDurations = mutableMapOf<ShotPreset, Long>()
    private var activePreset = ShotPreset.MID
    private var durationMs = 480L
    private var targetSizeDp = DEFAULT_TARGET_SIZE_DP
    private var isHoldMode = true
    private var isTargetLocked = false
    private var autoDetectEnabled = false
    private var isTiroVisible = false
    private var isFiring = false
    private var shotDispatchStartMs = 0L

    private var pendingShotRunnable: Runnable? = null
    private var badgeFlashText: String? = null
    private var badgeFlashColor: String? = null
    private var clearFlashRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        loadPresetsFromPrefs()
        targetSizeDp = prefs.getInt(KEY_TARGET_SIZE_DP, DEFAULT_TARGET_SIZE_DP)
            .coerceIn(MIN_TARGET_SIZE_DP, MAX_TARGET_SIZE_DP)
        isHoldMode = prefs.getBoolean(KEY_IS_HOLD_MODE, true)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        autoDetectEnabled = ScreenCaptureService.isRunning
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
        cancelPendingShot()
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
        targetSizeDp = prefs.getInt(KEY_TARGET_SIZE_DP, DEFAULT_TARGET_SIZE_DP)
            .coerceIn(MIN_TARGET_SIZE_DP, MAX_TARGET_SIZE_DP)
        msText?.text = "$durationMs ms"
        updatePresetButtons()
        applyTargetSizeLayout()
    }

    fun adjustTargetSize(deltaDp: Int) {
        val next = (targetSizeDp + deltaDp).coerceIn(MIN_TARGET_SIZE_DP, MAX_TARGET_SIZE_DP)
        if (next == targetSizeDp) return
        val oldPx = dp(targetSizeDp)
        val newPx = dp(next)
        targetSizeDp = next
        prefs.edit().putInt(KEY_TARGET_SIZE_DP, targetSizeDp).apply()

        // Keep center stationary while resizing
        targetParams.x -= (newPx - oldPx) / 2
        targetParams.y -= (newPx - oldPx) / 2
        prefs.edit()
            .putInt(KEY_TARGET_X, targetParams.x)
            .putInt(KEY_TARGET_Y, targetParams.y)
            .apply()

        applyTargetSizeLayout()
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
        val sizePx = dp(targetSizeDp)
        val (tx, ty) = computeDefaultTargetTopLeft(sizePx)
        val bx = dp(24)
        val by = dp(24)
        prefs.edit()
            .putInt(KEY_TARGET_X, tx)
            .putInt(KEY_TARGET_Y, ty)
            .putInt(KEY_BAR_X, bx)
            .putInt(KEY_BAR_Y, by)
            .apply()

        targetView?.let { tv ->
            if (!isFiring) {
                tv.visibility = View.VISIBLE
            }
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

    fun onCaptureStateChanged(running: Boolean) {
        autoDetectEnabled = running
        if (!running) {
            isTiroVisible = false
        }
        applyTargetTouchState()
    }

    fun onShootButtonDetected(visible: Boolean) {
        if (!autoDetectEnabled || isFiring) return
        if (visible == isTiroVisible) return
        isTiroVisible = visible
        applyTargetTouchState()
    }

    fun getTargetCircleForDetection(): TargetCircle? {
        val tv = targetView ?: return null
        if (tv.visibility != View.VISIBLE || tv.width <= 0 || tv.height <= 0) return null
        val loc = IntArray(2)
        tv.getLocationOnScreen(loc)
        val radius = minOf(tv.width, tv.height) / 2f
        return TargetCircle(
            cx = loc[0] + tv.width / 2f,
            cy = loc[1] + tv.height / 2f,
            radius = radius
        )
    }

    private fun computeDefaultTargetTopLeft(sizePx: Int): Pair<Int, Int> {
        val (w, h) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
        val tx = (w * 0.915f - sizePx / 2f).toInt().coerceIn(0, (w - sizePx).coerceAtLeast(0))
        val ty = (h * 0.715f - sizePx / 2f).toInt().coerceIn(0, (h - sizePx).coerceAtLeast(0))
        return tx to ty
    }

    private fun loadPresetsFromPrefs() {
        activePreset = ShotPreset.fromKey(prefs.getString(KEY_ACTIVE_PRESET, null))
        for (preset in ShotPreset.entries) {
            presetDurations[preset] = readPresetDuration(prefs, preset)
        }
        durationMs = presetDurations[activePreset] ?: activePreset.defaultMs
    }

    private fun applyTargetSizeLayout() {
        val tv = targetView ?: return
        val px = dp(targetSizeDp)
        targetParams.width = px
        targetParams.height = px
        safeUpdateLayout(tv, targetParams)
        tv.invalidate()
    }

    private fun showOverlay() {
        if (controlView != null) return

        autoDetectEnabled = ScreenCaptureService.isRunning
        isTiroVisible = false
        isTargetLocked = false

        val targetPx = dp(targetSizeDp)
        val (defaultTx, defaultTy) = computeDefaultTargetTopLeft(targetPx)
        val tx = prefs.getInt(KEY_TARGET_X, defaultTx)
        val ty = prefs.getInt(KEY_TARGET_Y, defaultTy)
        val bx = prefs.getInt(KEY_BAR_X, dp(24))
        val by = prefs.getInt(KEY_BAR_Y, dp(24))

        // 1. Target overlay over the game's TIRO button
        targetParams = makeOverlayParams(targetPx, targetPx, tx, ty, touchable = true)

        val target = TargetRingView(this)
        target.setOnTouchListener(createTargetTouchListener(target))
        targetView = target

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

        // Top row: drag handle, auto status badge, mode toggle, ms readout, lock, close
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dragHandle = TextView(this).apply {
            text = "⋮⋮"
            textSize = 16f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(dp(4), dp(2), dp(6), dp(2))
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

        autoBadge = TextView(this).apply {
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(6), dp(3), dp(6), dp(3))
        }
        topRow.addView(autoBadge, smallLp(4))

        modeBtn = makeSmallButton(if (isHoldMode) "HOLD" else "TAP", "#2563EB") {
            isHoldMode = !isHoldMode
            prefs.edit().putBoolean(KEY_IS_HOLD_MODE, isHoldMode).apply()
            modeBtn?.text = if (isHoldMode) "HOLD" else "TAP"
        }
        topRow.addView(modeBtn, smallLp(4))

        msText = TextView(this).apply {
            text = "$durationMs ms"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(4), 0)
        }
        topRow.addView(msText)

        sizeDownBtn = makeSmallButton("Sz-", "#374151") {
            adjustTargetSize(-6)
        }
        topRow.addView(sizeDownBtn, smallLp(3))

        sizeUpBtn = makeSmallButton("Sz+", "#374151") {
            adjustTargetSize(6)
        }
        topRow.addView(sizeUpBtn, smallLp(4))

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
        updateAutoBadge()
    }

    private fun hideOverlay() {
        cancelPendingShot()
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
        autoBadge = null
        modeBtn = null
        lockBtn = null
        sizeDownBtn = null
        sizeUpBtn = null
        shootBtn = null
        presetButtons.clear()
    }

    private fun createTargetTouchListener(target: TargetRingView): View.OnTouchListener {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        return View.OnTouchListener { _, event ->
            if (!isTargetLocked) {
                // Alignment mode: drag circle over TIRO button
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = targetParams.x
                        startY = targetParams.y
                        touchX = event.rawX
                        touchY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        targetParams.x = startX + (event.rawX - touchX).toInt()
                        targetParams.y = startY + (event.rawY - touchY).toInt()
                        safeUpdateLayout(target, targetParams)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        prefs.edit()
                            .putInt(KEY_TARGET_X, targetParams.x)
                            .putInt(KEY_TARGET_Y, targetParams.y)
                            .apply()
                        true
                    }
                    else -> false
                }
            } else {
                // Locked + armed over TIRO: quick tap triggers the timed shot
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> !isFiring
                    MotionEvent.ACTION_UP -> {
                        if (autoDetectEnabled && isTiroVisible && !isFiring) {
                            fireShot()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun toggleTargetLock() {
        isTargetLocked = !isTargetLocked
        lockBtn?.text = if (isTargetLocked) "MOVE" else "LOCK"
        val sizeVisibility = if (isTargetLocked) View.GONE else View.VISIBLE
        sizeDownBtn?.visibility = sizeVisibility
        sizeUpBtn?.visibility = sizeVisibility
        applyTargetTouchState()
    }

    private fun applyTargetTouchState() {
        val tv = targetView ?: return
        val shouldBeTouchable = when {
            isFiring -> false
            !isTargetLocked -> true
            autoDetectEnabled && isTiroVisible -> true
            else -> false
        }

        val desiredVisibility = if (isFiring) View.GONE else View.VISIBLE
        val visibilityChanged = tv.visibility != desiredVisibility
        if (visibilityChanged) {
            tv.visibility = desiredVisibility
        }

        val currentlyTouchable =
            (targetParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
        val flagsChanged = currentlyTouchable != shouldBeTouchable
        if (flagsChanged) {
            targetParams.flags = if (shouldBeTouchable) {
                targetParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            } else {
                targetParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
        }

        if (flagsChanged || visibilityChanged) {
            safeUpdateLayout(tv, targetParams)
        }
        tv.invalidate()
        updateAutoBadge()
    }

    private fun flashBadge(text: String, color: String, durationMs: Long) {
        clearFlashRunnable?.let { mainHandler.removeCallbacks(it) }
        badgeFlashText = text
        badgeFlashColor = color
        val runnable = Runnable {
            badgeFlashText = null
            badgeFlashColor = null
            clearFlashRunnable = null
            updateAutoBadge()
        }
        clearFlashRunnable = runnable
        mainHandler.postDelayed(runnable, durationMs)
    }

    private fun clearBadgeFlash() {
        clearFlashRunnable?.let { mainHandler.removeCallbacks(it) }
        clearFlashRunnable = null
        badgeFlashText = null
        badgeFlashColor = null
    }

    private fun updateAutoBadge() {
        val badge = autoBadge ?: return
        val flashText = badgeFlashText
        val flashColor = badgeFlashColor
        val (label, color) = when {
            isFiring -> (if (isHoldMode) "HOLD" else "TAP") to "#D97706"
            flashText != null && flashColor != null -> flashText to flashColor
            !autoDetectEnabled -> "OFF" to "#4B5563"
            !isTargetLocked -> "ALIGN" to "#0284C7"
            isTiroVisible -> "TIRO" to "#16A34A"
            else -> "PASS" to "#374151"
        }
        badge.text = label
        badge.background = GradientDrawable().apply {
            setColor(Color.parseColor(color))
            cornerRadius = dp(5).toFloat()
        }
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

    private fun fireShot() {
        val circle = getTargetCircleForDetection() ?: return
        if (isFiring) return

        val cx = circle.cx.coerceAtLeast(1f)
        val cy = circle.cy.coerceAtLeast(1f)

        // Hide and make overlay pass-through BEFORE dispatchGesture so it can't swallow its own press
        isFiring = true
        clearBadgeFlash()
        setShootButtonColor("#D97706")
        applyTargetTouchState()

        val runnable = Runnable {
            pendingShotRunnable = null
            dispatchShotGesture(cx, cy)
        }
        pendingShotRunnable = runnable
        mainHandler.postDelayed(runnable, PRE_DISPATCH_DELAY_MS)
    }

    private fun dispatchShotGesture(cx: Float, cy: Float) {
        if (targetView == null) {
            finishShotState()
            return
        }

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

        shotDispatchStartMs = SystemClock.elapsedRealtime()
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    val elapsed = SystemClock.elapsedRealtime() - shotDispatchStartMs
                    flashBadge("OK $elapsed", "#0D9488", 650L)
                    finishShotState()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    val elapsed = SystemClock.elapsedRealtime() - shotDispatchStartMs
                    flashBadge("C $elapsed", "#E11D48", 1200L)
                    finishShotState()
                }
            },
            null
        )

        if (!accepted) {
            flashBadge("REJ", "#DC2626", 1200L)
            finishShotState()
        }
    }

    private fun finishShotState() {
        isFiring = false
        setShootButtonColor("#16A34A")
        applyTargetTouchState()
    }

    private fun cancelPendingShot() {
        pendingShotRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingShotRunnable = null
        clearBadgeFlash()
        isFiring = false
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
        onSave: (Int, Int) -> Unit
    ): View.OnTouchListener {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        return View.OnTouchListener { _, event ->
            when (event.actionMasked) {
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
            setPadding(dp(7), dp(6), dp(7), dp(6))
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

    private inner class TargetRingView(context: Context) : View(context) {
        private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3).toFloat()
            color = Color.parseColor("#22C55E")
        }
        private val innerSamplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = Color.parseColor("#F97316")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#2222C55E")
        }
        private val faintLockedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
            color = Color.parseColor("#44EF4444")
        }
        private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = Color.WHITE
        }

        override fun onDraw(canvas: Canvas) {
            // Must draw nothing when locked + Auto-Detect ON so screen capture reads real pixels
            if (isTargetLocked && autoDetectEnabled) return

            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f - dp(2)
            if (r <= 0f) return

            if (isTargetLocked) {
                canvas.drawCircle(cx, cy, r, faintLockedPaint)
                return
            }

            // Alignment guides: green ring = white outer ring sample, orange ring = basketball sample
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r * 0.78f, outerRingPaint)
            canvas.drawCircle(cx, cy, r * 0.30f, innerSamplePaint)

            val cross = dp(7).toFloat()
            canvas.drawLine(cx - cross, cy, cx + cross, cy, crossPaint)
            canvas.drawLine(cx, cy - cross, cx, cy + cross, crossPaint)
        }
    }
}
