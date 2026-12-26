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
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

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
        const val KEY_BAR_COLLAPSED = "bar_collapsed"
        const val KEY_FLOAT_SHOOT_X = "float_shoot_x"
        const val KEY_FLOAT_SHOOT_Y = "float_shoot_y"

        const val DEFAULT_TARGET_SIZE_DP = 96
        const val MIN_TARGET_SIZE_DP = 56
        const val MAX_TARGET_SIZE_DP = 160

        private const val FLOAT_SHOOT_WIDTH_DP = 76
        private const val FLOAT_SHOOT_HEIGHT_DP = 36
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
    private var topRow: LinearLayout? = null
    private var presetRow: LinearLayout? = null
    private var bottomRow: LinearLayout? = null
    private var targetView: TargetRingView? = null
    private var floatShootView: TextView? = null
    private lateinit var controlParams: WindowManager.LayoutParams
    private lateinit var targetParams: WindowManager.LayoutParams
    private lateinit var floatShootParams: WindowManager.LayoutParams

    private var msText: TextView? = null
    private var autoBadge: TextView? = null
    private var modeBtn: Button? = null
    private var lockBtn: Button? = null
    private var sizeDownBtn: Button? = null
    private var sizeUpBtn: Button? = null
    private var collapseBtn: Button? = null
    private var closeBtn: Button? = null
    private var shootBtn: Button? = null
    private val presetButtons = mutableMapOf<ShotPreset, Button>()

    private val presetDurations = mutableMapOf<ShotPreset, Long>()
    private var activePreset = ShotPreset.MID
    private var durationMs = 480L
    private var targetSizeDp = DEFAULT_TARGET_SIZE_DP
    private var isHoldMode = true
    private var isCollapsed = false
    private var isTargetLocked = false
    private var autoDetectEnabled = false
    private var isTiroVisible = false
    private var isFiring = false
    private var isFloatShootPressed = false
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
        isCollapsed = prefs.getBoolean(KEY_BAR_COLLAPSED, false)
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
        val fw = dp(FLOAT_SHOOT_WIDTH_DP)
        val fh = dp(FLOAT_SHOOT_HEIGHT_DP)
        val (fx, fy) = computeDefaultFloatShootTopLeft(fw, fh)
        val bx = dp(24)
        val by = dp(24)
        prefs.edit()
            .putInt(KEY_TARGET_X, tx)
            .putInt(KEY_TARGET_Y, ty)
            .putInt(KEY_FLOAT_SHOOT_X, fx)
            .putInt(KEY_FLOAT_SHOOT_Y, fy)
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
        floatShootView?.let { fs ->
            floatShootParams.x = fx
            floatShootParams.y = fy
            safeUpdateLayout(fs, floatShootParams)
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

    private fun getScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.maximumWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    private fun computeDefaultTargetTopLeft(sizePx: Int): Pair<Int, Int> {
        val (w, h) = getScreenSize()
        val tx = (w * 0.92f - sizePx / 2f).toInt().coerceIn(0, (w - sizePx).coerceAtLeast(0))
        val ty = (h * 0.72f - sizePx / 2f).toInt().coerceIn(0, (h - sizePx).coerceAtLeast(0))
        return tx to ty
    }

    private fun computeDefaultFloatShootTopLeft(widthPx: Int, heightPx: Int): Pair<Int, Int> {
        val (w, h) = getScreenSize()
        val fx = (w * 0.835f - widthPx / 2f).toInt().coerceIn(0, (w - widthPx).coerceAtLeast(0))
        val fy = (h * 0.64f - heightPx / 2f).toInt().coerceIn(0, (h - heightPx).coerceAtLeast(0))
        return fx to fy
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
        isFloatShootPressed = false

        val targetPx = dp(targetSizeDp)
        val (defaultTx, defaultTy) = computeDefaultTargetTopLeft(targetPx)
        val tx = prefs.getInt(KEY_TARGET_X, defaultTx)
        val ty = prefs.getInt(KEY_TARGET_Y, defaultTy)

        val floatW = dp(FLOAT_SHOOT_WIDTH_DP)
        val floatH = dp(FLOAT_SHOOT_HEIGHT_DP)
        val (defaultFx, defaultFy) = computeDefaultFloatShootTopLeft(floatW, floatH)
        val fx = prefs.getInt(KEY_FLOAT_SHOOT_X, defaultFx)
        val fy = prefs.getInt(KEY_FLOAT_SHOOT_Y, defaultFy)

        val bx = prefs.getInt(KEY_BAR_X, dp(24))
        val by = prefs.getInt(KEY_BAR_Y, dp(24))

        // 1. Target overlay over the game's TIRO button
        targetParams = makeOverlayParams(targetPx, targetPx, tx, ty, touchable = true)

        val target = TargetRingView(this)
        target.setOnTouchListener(createTargetTouchListener(target))
        targetView = target

        // 2. Rectangular floating SHOOT button (moveable when unlocked, locked with LOCK)
        floatShootParams = makeOverlayParams(floatW, floatH, fx, fy, touchable = true)

        val floatShoot = TextView(this).apply {
            textSize = 11f
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        floatShoot.setOnTouchListener(createFloatShootTouchListener(floatShoot))
        floatShootView = floatShoot

        // 3. Collapsible floating control bar (collapses to pill-only chip with no grip)
        controlParams = makeOverlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            bx,
            by,
            touchable = true
        )

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        bar.setOnTouchListener(
            makeDragListener(
                bar,
                controlParams,
                onSave = { x, y ->
                    prefs.edit().putInt(KEY_BAR_X, x).putInt(KEY_BAR_Y, y).apply()
                }
            )
        )

        // Top row: live pill (tap to fold/unfold, drag to move), mode, ms, size, lock, collapse, close
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        autoBadge = TextView(this).apply {
            isSingleLine = true
            maxLines = 1
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        autoBadge?.setOnTouchListener(createPillTouchListener(bar))
        top.addView(autoBadge, smallLp(4))

        modeBtn = makeSmallButton(if (isHoldMode) "HOLD" else "TAP", "#2563EB") {
            isHoldMode = !isHoldMode
            prefs.edit().putBoolean(KEY_IS_HOLD_MODE, isHoldMode).apply()
            modeBtn?.text = if (isHoldMode) "HOLD" else "TAP"
        }
        top.addView(modeBtn, smallLp(4))

        msText = TextView(this).apply {
            text = "$durationMs ms"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(4), 0)
        }
        top.addView(msText)

        sizeDownBtn = makeSmallButton("Sz-", "#374151") {
            adjustTargetSize(-6)
        }
        top.addView(sizeDownBtn, smallLp(3))

        sizeUpBtn = makeSmallButton("Sz+", "#374151") {
            adjustTargetSize(6)
        }
        top.addView(sizeUpBtn, smallLp(4))

        lockBtn = makeSmallButton("LOCK", "#D97706") {
            toggleTargetLock()
        }
        top.addView(lockBtn, smallLp(4))

        collapseBtn = makeSmallButton("−", "#4B5563") {
            if (!isCollapsed) {
                toggleCollapsed()
            }
        }
        top.addView(collapseBtn, smallLp(3))

        closeBtn = makeSmallButton("×", "#4B5563") {
            hideOverlay()
        }
        top.addView(closeBtn, smallLp(0))

        topRow = top
        bar.addView(
            top,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        )

        // Preset row: 3PT, Mid, Free Throw
        val presetsContainer = LinearLayout(this).apply {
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
            presetsContainer.addView(btn, smallLp(endMargin))
        }
        updatePresetButtons()

        presetRow = presetsContainer
        bar.addView(
            presetsContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        )

        // Bottom row: -10, -1, +1, +10, SHOOT
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val steps = listOf("-10" to -10L, "-1" to -1L, "+1" to 1L, "+10" to 10L)
        for ((label, delta) in steps) {
            bottom.addView(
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
        bottom.addView(shootBtn, smallLp(0))

        bottomRow = bottom
        bar.addView(bottom)
        controlView = bar

        applyCollapsedState()
        updateFloatShootAppearance()
        windowManager.addView(target, targetParams)
        windowManager.addView(floatShoot, floatShootParams)
        windowManager.addView(bar, controlParams)
    }

    private fun hideOverlay() {
        cancelPendingShot()
        targetView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        floatShootView?.let {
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
        floatShootView = null
        controlView = null
        topRow = null
        presetRow = null
        bottomRow = null
        msText = null
        autoBadge = null
        modeBtn = null
        lockBtn = null
        sizeDownBtn = null
        sizeUpBtn = null
        collapseBtn = null
        closeBtn = null
        shootBtn = null
        presetButtons.clear()
    }

    private fun toggleCollapsed() {
        isCollapsed = !isCollapsed
        prefs.edit().putBoolean(KEY_BAR_COLLAPSED, isCollapsed).apply()
        applyCollapsedState()
    }

    private fun applyCollapsedState() {
        val bar = controlView ?: return
        val expandedVisibility = if (isCollapsed) View.GONE else View.VISIBLE
        val sizeVisibility = if (isCollapsed || isTargetLocked) View.GONE else View.VISIBLE

        modeBtn?.visibility = expandedVisibility
        msText?.visibility = expandedVisibility
        sizeDownBtn?.visibility = sizeVisibility
        sizeUpBtn?.visibility = sizeVisibility
        lockBtn?.visibility = expandedVisibility
        collapseBtn?.visibility = expandedVisibility
        closeBtn?.visibility = expandedVisibility
        presetRow?.visibility = expandedVisibility
        bottomRow?.visibility = expandedVisibility

        (topRow?.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = if (isCollapsed) 0 else dp(6)
            topRow?.layoutParams = lp
        }

        autoBadge?.let { badge ->
            (badge.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.marginEnd = if (isCollapsed) 0 else dp(4)
                badge.layoutParams = lp
            }
            if (isCollapsed) {
                badge.textSize = 11f
                badge.setPadding(dp(12), dp(6), dp(12), dp(6))
                badge.minWidth = dp(56)
                badge.minimumWidth = dp(56)
                badge.minHeight = dp(30)
                badge.minimumHeight = dp(30)
            } else {
                badge.textSize = 10f
                badge.setPadding(dp(6), dp(3), dp(6), dp(3))
                badge.minWidth = 0
                badge.minimumWidth = 0
                badge.minHeight = 0
                badge.minimumHeight = 0
            }
        }

        if (isCollapsed) {
            bar.setPadding(0, 0, 0, 0)
            bar.background = null
        } else {
            bar.setPadding(dp(8), dp(6), dp(8), dp(6))
            bar.background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC111827"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
        }

        updateAutoBadge()

        if (!isCollapsed) {
            bar.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val (w, h) = getScreenSize()
            val maxX = (w - bar.measuredWidth).coerceAtLeast(0)
            val maxY = (h - bar.measuredHeight).coerceAtLeast(0)
            controlParams.x = controlParams.x.coerceIn(0, maxX)
            controlParams.y = controlParams.y.coerceIn(0, maxY)
        }

        if (bar.isAttachedToWindow) {
            safeUpdateLayout(bar, controlParams)
        }
    }

    private fun createFloatShootTouchListener(view: TextView): View.OnTouchListener {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false

        return View.OnTouchListener { _, event ->
            if (!isTargetLocked) {
                // Unlocked: drag rectangular button into place (between TIRO and CROSSOVER)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = floatShootParams.x
                        startY = floatShootParams.y
                        downRawX = event.rawX
                        downRawY = event.rawY
                        isDragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            isDragging = true
                        }
                        if (isDragging) {
                            val (w, h) = getScreenSize()
                            val maxX = (w - floatShootParams.width).coerceAtLeast(0)
                            val maxY = (h - floatShootParams.height).coerceAtLeast(0)
                            floatShootParams.x = (startX + dx.toInt()).coerceIn(0, maxX)
                            floatShootParams.y = (startY + dy.toInt()).coerceIn(0, maxY)
                            safeUpdateLayout(view, floatShootParams)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (isDragging) {
                            prefs.edit()
                                .putInt(KEY_FLOAT_SHOOT_X, floatShootParams.x)
                                .putInt(KEY_FLOAT_SHOOT_Y, floatShootParams.y)
                                .apply()
                        }
                        isDragging = false
                        true
                    }
                    else -> false
                }
            } else {
                // Locked: position fixed; quick tap fires timed shot after finger lifts
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (isFiring) return@OnTouchListener false
                        isFloatShootPressed = true
                        updateFloatShootAppearance()
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        isFloatShootPressed = false
                        updateFloatShootAppearance()
                        if (!isFiring) {
                            fireShot()
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        isFloatShootPressed = false
                        updateFloatShootAppearance()
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun createPillTouchListener(bar: View): View.OnTouchListener {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false

        return View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = controlParams.x
                    startY = controlParams.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        controlParams.x = startX + dx.toInt()
                        controlParams.y = startY + dy.toInt()
                        safeUpdateLayout(bar, controlParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        prefs.edit()
                            .putInt(KEY_BAR_X, controlParams.x)
                            .putInt(KEY_BAR_Y, controlParams.y)
                            .apply()
                    } else {
                        toggleCollapsed()
                    }
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (isDragging) {
                        prefs.edit()
                            .putInt(KEY_BAR_X, controlParams.x)
                            .putInt(KEY_BAR_Y, controlParams.y)
                            .apply()
                    }
                    isDragging = false
                    true
                }
                else -> false
            }
        }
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
        isFloatShootPressed = false
        lockBtn?.text = if (isTargetLocked) "MOVE" else "LOCK"
        val sizeVisibility = if (isTargetLocked || isCollapsed) View.GONE else View.VISIBLE
        sizeDownBtn?.visibility = sizeVisibility
        sizeUpBtn?.visibility = sizeVisibility
        applyTargetTouchState()
        applyFloatShootState()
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

    private fun applyFloatShootState() {
        val fs = floatShootView ?: return
        val shouldBeTouchable = !isFiring
        val currentlyTouchable =
            (floatShootParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
        if (currentlyTouchable != shouldBeTouchable) {
            floatShootParams.flags = if (shouldBeTouchable) {
                floatShootParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            } else {
                floatShootParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            if (fs.isAttachedToWindow) {
                safeUpdateLayout(fs, floatShootParams)
            }
        }
        updateFloatShootAppearance()
    }

    private fun updateFloatShootAppearance() {
        val fs = floatShootView ?: return
        val radius = dp(8).toFloat()
        val drawable = GradientDrawable().apply {
            cornerRadius = radius
            when {
                isFiring -> {
                    setColor(Color.parseColor("#E6D97706"))
                    setStroke(dp(1), Color.parseColor("#CCFFFFFF"))
                }
                !isTargetLocked -> {
                    setColor(Color.parseColor("#CC0284C7"))
                    setStroke(
                        dp(2),
                        Color.parseColor("#7DD3FC"),
                        dp(4).toFloat(),
                        dp(3).toFloat()
                    )
                }
                isFloatShootPressed -> {
                    setColor(Color.parseColor("#FF22C55E"))
                    setStroke(dp(1), Color.WHITE)
                }
                else -> {
                    setColor(Color.parseColor("#BB16A34A"))
                    setStroke(dp(1), Color.parseColor("#88FFFFFF"))
                }
            }
        }
        fs.text = when {
            isFiring -> if (isHoldMode) "HOLD" else "TAP"
            !isTargetLocked -> "✛ SHOOT"
            else -> "SHOOT"
        }
        fs.background = drawable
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
            cornerRadius = dp(if (isCollapsed) 10 else 5).toFloat()
            if (isCollapsed) {
                setStroke(dp(1), Color.parseColor("#88FFFFFF"))
            }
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

        // Hide target and disable floating shoot touch BEFORE dispatchGesture so neither swallows its own press
        isFiring = true
        isFloatShootPressed = false
        clearBadgeFlash()
        setShootButtonColor("#D97706")
        applyTargetTouchState()
        applyFloatShootState()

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
        isFloatShootPressed = false
        setShootButtonColor("#16A34A")
        applyTargetTouchState()
        applyFloatShootState()
    }

    private fun cancelPendingShot() {
        pendingShotRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingShotRunnable = null
        clearBadgeFlash()
        isFiring = false
        isFloatShootPressed = false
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
