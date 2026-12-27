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
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.EnumMap
import kotlin.math.abs

class ShotTimerService : AccessibilityService() {

    enum class ShotPreset(
        val key: String,
        val overlayLabel: String,
        val displayName: String,
        val defaultMs: Long
    ) {
        THREE_PT("preset_3pt_ms", "3PT", "3PT", 477L),
        MID("preset_mid_ms", "Mid", "Mid", 477L),
        FREE_THROW("preset_ft_ms", "Free Throw", "Free Throw", 477L);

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
        const val KEY_BAR_COLLAPSED = "bar_collapsed"
        const val KEY_FLOAT_SHOOT_X = "float_shoot_x"
        const val KEY_FLOAT_SHOOT_Y = "float_shoot_y"

        private const val TARGET_SIZE_DP = 48
        private const val FLOAT_SHOOT_WIDTH_DP = 76
        private const val FLOAT_SHOOT_HEIGHT_DP = 36
        private const val TAP_STROKE_MS = 16L
        private const val FALLBACK_DISPATCH_DELAY_MS = 35L
        private const val OK_FLASH_MS = 650L
        private const val ERR_FLASH_MS = 1200L

        private const val COLOR_BAR_BG = 0xCC111827.toInt()
        private const val COLOR_BAR_STROKE = 0x44FFFFFF
        private const val COLOR_PILL_STROKE = 0x88FFFFFF.toInt()
        private const val COLOR_BLUE = 0xFF2563EB.toInt()
        private const val COLOR_SKY = 0xFF0284C7.toInt()
        private const val COLOR_GREEN = 0xFF16A34A.toInt()
        private const val COLOR_AMBER = 0xFFD97706.toInt()
        private const val COLOR_TEAL = 0xFF0D9488.toInt()
        private const val COLOR_CRIMSON = 0xFFE11D48.toInt()
        private const val COLOR_RED = 0xFFDC2626.toInt()
        private const val COLOR_SLATE = 0xFF374151.toInt()
        private const val COLOR_GRAY = 0xFF4B5563.toInt()
        private const val COLOR_PURPLE = 0xFF7C3AED.toInt()
        private const val COLOR_PURPLE_STROKE = 0xFFC4B5FD.toInt()

        private const val COLOR_FLOAT_FIRING = 0xE6D97706.toInt()
        private const val COLOR_FLOAT_FIRING_STROKE = 0xCCFFFFFF.toInt()
        private const val COLOR_FLOAT_UNLOCKED = 0xCC0284C7.toInt()
        private const val COLOR_FLOAT_UNLOCKED_STROKE = 0xFF7DD3FC.toInt()
        private const val COLOR_FLOAT_PRESSED = 0xFF22C55E.toInt()
        private const val COLOR_FLOAT_LOCKED = 0xBB16A34A.toInt()

        private const val COLOR_TARGET_FILL = 0x3322C55E
        private const val COLOR_TARGET_RING = 0xFF22C55E.toInt()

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
    private var gestureThread: HandlerThread? = null
    private var gestureHandler: Handler? = null

    private lateinit var prefs: SharedPreferences
    private lateinit var windowManager: WindowManager

    private var density = 1f
    private var stroke1Px = 1
    private var stroke2Px = 2
    private var dashLenPx = 4f
    private var dashGapPx = 3f
    private var overlapPadPx = 4
    private var pillCornerCollapsedPx = 10f
    private var pillCornerExpandedPx = 5f
    private var targetSizePx = 48
    private var floatShootWidthPx = 76
    private var floatShootHeightPx = 36

    private var controlView: LinearLayout? = null
    private var topRow: LinearLayout? = null
    private var presetRow: LinearLayout? = null
    private var bottomRow: LinearLayout? = null
    private var targetView: TargetCrosshairView? = null
    private var floatShootView: TextView? = null
    private lateinit var controlParams: WindowManager.LayoutParams
    private lateinit var targetParams: WindowManager.LayoutParams
    private lateinit var floatShootParams: WindowManager.LayoutParams

    private var msText: TextView? = null
    private var autoBadge: TextView? = null
    private var modeBtn: Button? = null
    private var lockBtn: Button? = null
    private var collapseBtn: Button? = null
    private var closeBtn: Button? = null
    private var shootBtn: Button? = null
    private val presetButtons = EnumMap<ShotPreset, Button>(ShotPreset::class.java)
    private val presetBgDrawables = EnumMap<ShotPreset, GradientDrawable>(ShotPreset::class.java)

    private lateinit var barBgDrawable: GradientDrawable
    private lateinit var pillBgDrawable: GradientDrawable
    private lateinit var shootBtnBgDrawable: GradientDrawable
    private lateinit var floatShootBgDrawable: GradientDrawable

    private val presetDurations = EnumMap<ShotPreset, Long>(ShotPreset::class.java)
    private var activePreset = ShotPreset.MID
    private var durationMs = 477L
    private var isHoldMode = true
    private var isCollapsed = false
    private var isTargetLocked = false
    private var isFiring = false
    private var isFloatShootPressed = false

    private var restoreFloatTouchAfterShot = false
    private var restoreBarTouchAfterShot = false

    private val locArray = IntArray(2)
    private val gesturePath = Path()
    private var lockedCenterX = 0f
    private var lockedCenterY = 0f
    private var cachedGesture: GestureDescription? = null
    private var cachedGestureValid = false

    @Volatile
    private var shotDispatchStartNs = 0L

    private var pendingShotRunnable: Runnable? = null
    private var badgeFlashText: String? = null
    private var badgeFlashColor = 0
    private var clearFlashRunnable: Runnable? = null

    private val clearFlashAction = Runnable {
        badgeFlashText = null
        clearFlashRunnable = null
        updateBadge()
    }

    private val gestureCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            val elapsedMs = (SystemClock.elapsedRealtimeNanos() - shotDispatchStartNs + 500_000L) / 1_000_000L
            mainHandler.post {
                flashBadge("OK $elapsedMs", COLOR_TEAL, OK_FLASH_MS)
                finishShotState()
            }
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            val elapsedMs = (SystemClock.elapsedRealtimeNanos() - shotDispatchStartNs + 500_000L) / 1_000_000L
            mainHandler.post {
                flashBadge("C $elapsedMs", COLOR_CRIMSON, ERR_FLASH_MS)
                finishShotState()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        density = resources.displayMetrics.density
        stroke1Px = dp(1)
        stroke2Px = dp(2)
        dashLenPx = dp(4).toFloat()
        dashGapPx = dp(3).toFloat()
        overlapPadPx = dp(4)
        pillCornerCollapsedPx = dp(10).toFloat()
        pillCornerExpandedPx = dp(5).toFloat()
        targetSizePx = dp(TARGET_SIZE_DP)
        floatShootWidthPx = dp(FLOAT_SHOOT_WIDTH_DP)
        floatShootHeightPx = dp(FLOAT_SHOOT_HEIGHT_DP)

        barBgDrawable = GradientDrawable().apply {
            setColor(COLOR_BAR_BG)
            cornerRadius = dp(12).toFloat()
            setStroke(stroke1Px, COLOR_BAR_STROKE)
        }
        pillBgDrawable = GradientDrawable().apply {
            setColor(COLOR_SKY)
            cornerRadius = pillCornerExpandedPx
        }
        shootBtnBgDrawable = GradientDrawable().apply {
            setColor(COLOR_GREEN)
            cornerRadius = dp(6).toFloat()
        }
        floatShootBgDrawable = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
        }

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        loadPresetsFromPrefs()
        isHoldMode = prefs.getBoolean(KEY_IS_HOLD_MODE, true)
        isCollapsed = prefs.getBoolean(KEY_BAR_COLLAPSED, false)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (gestureThread == null) {
            val thread = HandlerThread("ShotTimerGesture", Process.THREAD_PRIORITY_URGENT_DISPLAY)
            thread.start()
            gestureThread = thread
            gestureHandler = Handler(thread.looper)
        }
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
        gestureThread?.quitSafely()
        gestureThread = null
        gestureHandler = null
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
        cachedGestureValid = false
        updatePresetButtons()
        if (isTargetLocked) {
            rebuildCachedGesture(lockedCenterX, lockedCenterY)
        }
    }

    fun selectPreset(preset: ShotPreset) {
        activePreset = preset
        durationMs = presetDurations[preset] ?: preset.defaultMs
        prefs.edit()
            .putString(KEY_ACTIVE_PRESET, preset.key)
            .putLong(KEY_DURATION_MS, durationMs)
            .apply()
        msText?.text = "$durationMs ms"
        cachedGestureValid = false
        updatePresetButtons()
        if (isTargetLocked) {
            rebuildCachedGesture(lockedCenterX, lockedCenterY)
        }
    }

    fun applyDuration(ms: Long) {
        durationMs = ms.coerceIn(20L, 5000L)
        presetDurations[activePreset] = durationMs
        prefs.edit()
            .putLong(activePreset.key, durationMs)
            .putLong(KEY_DURATION_MS, durationMs)
            .apply()
        msText?.text = "$durationMs ms"
        cachedGestureValid = false
        if (isTargetLocked) {
            rebuildCachedGesture(lockedCenterX, lockedCenterY)
        }
    }

    fun resetPositions() {
        cancelPendingShot()
        isTargetLocked = false
        isFloatShootPressed = false
        cachedGestureValid = false

        val (tx, ty) = computeDefaultTargetTopLeft()
        val (fx, fy) = computeDefaultFloatShootTopLeft()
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
            tv.visibility = View.VISIBLE
            targetParams.x = tx
            targetParams.y = ty
            targetParams.flags = targetParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            safeUpdateLayout(tv, targetParams)
        }
        floatShootView?.let { fs ->
            floatShootParams.x = fx
            floatShootParams.y = fy
            floatShootParams.flags = floatShootParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            safeUpdateLayout(fs, floatShootParams)
        }
        controlView?.let { cv ->
            controlParams.x = bx
            controlParams.y = by
            controlParams.flags = controlParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            safeUpdateLayout(cv, controlParams)
        }
        lockBtn?.text = "LOCK"
        updateFloatShootAppearance()
        updateBadge()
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

    private fun computeDefaultTargetTopLeft(): Pair<Int, Int> {
        val (w, h) = getScreenSize()
        val tx = (w * 0.92f - targetSizePx / 2f).toInt().coerceIn(0, (w - targetSizePx).coerceAtLeast(0))
        val ty = (h * 0.72f - targetSizePx / 2f).toInt().coerceIn(0, (h - targetSizePx).coerceAtLeast(0))
        return tx to ty
    }

    private fun computeDefaultFloatShootTopLeft(): Pair<Int, Int> {
        val (w, h) = getScreenSize()
        val fx = (w * 0.835f - floatShootWidthPx / 2f).toInt().coerceIn(0, (w - floatShootWidthPx).coerceAtLeast(0))
        val fy = (h * 0.64f - floatShootHeightPx / 2f).toInt().coerceIn(0, (h - floatShootHeightPx).coerceAtLeast(0))
        return fx to fy
    }

    private fun loadPresetsFromPrefs() {
        activePreset = ShotPreset.fromKey(prefs.getString(KEY_ACTIVE_PRESET, null))
        for (preset in ShotPreset.entries) {
            presetDurations[preset] = readPresetDuration(prefs, preset)
        }
        durationMs = presetDurations[activePreset] ?: activePreset.defaultMs
    }

    private fun rebuildCachedGesture(cx: Float, cy: Float): GestureDescription {
        gesturePath.rewind()
        gesturePath.moveTo(cx, cy)

        val builder = GestureDescription.Builder()
        if (isHoldMode) {
            builder.addStroke(GestureDescription.StrokeDescription(gesturePath, 0L, durationMs))
        } else {
            val secondTapStart = durationMs.coerceAtLeast(TAP_STROKE_MS + 4L)
            builder.addStroke(GestureDescription.StrokeDescription(gesturePath, 0L, TAP_STROKE_MS))
            builder.addStroke(GestureDescription.StrokeDescription(gesturePath, secondTapStart, TAP_STROKE_MS))
        }
        val built = builder.build()
        cachedGesture = built
        cachedGestureValid = true
        return built
    }

    private fun showOverlay() {
        if (controlView != null) return

        isTargetLocked = false
        isFloatShootPressed = false
        cachedGestureValid = false

        val (defaultTx, defaultTy) = computeDefaultTargetTopLeft()
        val tx = prefs.getInt(KEY_TARGET_X, defaultTx)
        val ty = prefs.getInt(KEY_TARGET_Y, defaultTy)

        val (defaultFx, defaultFy) = computeDefaultFloatShootTopLeft()
        val fx = prefs.getInt(KEY_FLOAT_SHOOT_X, defaultFx)
        val fy = prefs.getInt(KEY_FLOAT_SHOOT_Y, defaultFy)

        val bx = prefs.getInt(KEY_BAR_X, dp(24))
        val by = prefs.getInt(KEY_BAR_Y, dp(24))

        // 1. Compact crosshair target (drag onto TIRO center, hides completely when locked)
        targetParams = makeOverlayParams(targetSizePx, targetSizePx, tx, ty)
        val target = TargetCrosshairView(this)
        target.setOnTouchListener(createTargetDragListener(target))
        targetView = target

        // 2. Rectangular floating SHOOT button (moveable when unlocked, locked with LOCK)
        floatShootParams = makeOverlayParams(floatShootWidthPx, floatShootHeightPx, fx, fy)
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

        // 3. Collapsible floating bar (collapses to pill-only chip without grip)
        controlParams = makeOverlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            bx,
            by
        )

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        bar.setOnTouchListener(
            makeDragListener(bar, controlParams) { x, y ->
                prefs.edit().putInt(KEY_BAR_X, x).putInt(KEY_BAR_Y, y).apply()
            }
        )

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
            background = pillBgDrawable
        }
        autoBadge?.setOnTouchListener(createPillTouchListener(bar))
        top.addView(autoBadge, smallLp(4))

        modeBtn = makeSmallButton(if (isHoldMode) "HOLD" else "TAP", COLOR_BLUE) {
            isHoldMode = !isHoldMode
            prefs.edit().putBoolean(KEY_IS_HOLD_MODE, isHoldMode).apply()
            modeBtn?.text = if (isHoldMode) "HOLD" else "TAP"
            cachedGestureValid = false
            if (isTargetLocked) {
                rebuildCachedGesture(lockedCenterX, lockedCenterY)
            }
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

        lockBtn = makeSmallButton("LOCK", COLOR_AMBER) {
            toggleTargetLock()
        }
        top.addView(lockBtn, smallLp(4))

        collapseBtn = makeSmallButton("−", COLOR_GRAY) {
            if (!isCollapsed) {
                toggleCollapsed()
            }
        }
        top.addView(collapseBtn, smallLp(3))

        closeBtn = makeSmallButton("×", COLOR_GRAY) {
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

        val presetsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        presetButtons.clear()
        presetBgDrawables.clear()
        val corner6 = dp(6).toFloat()
        val presets = ShotPreset.entries
        for ((index, preset) in presets.withIndex()) {
            val endMargin = if (index < presets.lastIndex) 4 else 0
            val bg = GradientDrawable().apply {
                setColor(COLOR_SLATE)
                cornerRadius = corner6
            }
            presetBgDrawables[preset] = bg
            val btn = makeSmallButton(preset.overlayLabel, COLOR_SLATE) {
                selectPreset(preset)
            }.apply {
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = bg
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

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        bottom.addView(makeSmallButton("-10", COLOR_SLATE) { applyDuration(durationMs - 10L) }, smallLp(4))
        bottom.addView(makeSmallButton("-1", COLOR_SLATE) { applyDuration(durationMs - 1L) }, smallLp(4))
        bottom.addView(makeSmallButton("+1", COLOR_SLATE) { applyDuration(durationMs + 1L) }, smallLp(4))
        bottom.addView(makeSmallButton("+10", COLOR_SLATE) { applyDuration(durationMs + 10L) }, smallLp(4))

        shootBtn = makeSmallButton("SHOOT", COLOR_GREEN) {
            fireShot()
        }.apply {
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setTypeface(null, Typeface.BOLD)
            background = shootBtnBgDrawable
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
        targetView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        floatShootView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        controlView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }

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
        collapseBtn = null
        closeBtn = null
        shootBtn = null
        presetButtons.clear()
        presetBgDrawables.clear()
        cachedGesture = null
        cachedGestureValid = false
    }

    private fun toggleCollapsed() {
        isCollapsed = !isCollapsed
        prefs.edit().putBoolean(KEY_BAR_COLLAPSED, isCollapsed).apply()
        applyCollapsedState()
    }

    private fun applyCollapsedState() {
        val bar = controlView ?: return
        val expandedVisibility = if (isCollapsed) View.GONE else View.VISIBLE

        modeBtn?.visibility = expandedVisibility
        msText?.visibility = expandedVisibility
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
            bar.background = barBgDrawable
        }

        updateBadge()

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

    private fun createTargetDragListener(target: View): View.OnTouchListener {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        return View.OnTouchListener { _, event ->
            if (isTargetLocked) return@OnTouchListener false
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
                    cachedGestureValid = false
                    prefs.edit()
                        .putInt(KEY_TARGET_X, targetParams.x)
                        .putInt(KEY_TARGET_Y, targetParams.y)
                        .apply()
                    true
                }
                else -> false
            }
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
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (isFiring) return@OnTouchListener false
                        isFloatShootPressed = true
                        updateFloatShootAppearance()
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        isFloatShootPressed = false
                        if (!isFiring) {
                            fireShot()
                        } else {
                            updateFloatShootAppearance()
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

    private fun toggleTargetLock() {
        val tv = targetView ?: return
        if (isFiring) return

        if (!isTargetLocked) {
            // Capture exact screen coordinates BEFORE hiding targetView
            if (tv.width > 0 && tv.height > 0 && tv.visibility == View.VISIBLE) {
                tv.getLocationOnScreen(locArray)
                lockedCenterX = (locArray[0] + tv.width / 2f).coerceAtLeast(1f)
                lockedCenterY = (locArray[1] + tv.height / 2f).coerceAtLeast(1f)
            } else {
                lockedCenterX = (targetParams.x + targetSizePx / 2f).coerceAtLeast(1f)
                lockedCenterY = (targetParams.y + targetSizePx / 2f).coerceAtLeast(1f)
            }

            isTargetLocked = true
            isFloatShootPressed = false
            rebuildCachedGesture(lockedCenterX, lockedCenterY)

            tv.visibility = View.GONE
            targetParams.flags = targetParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            safeUpdateLayout(tv, targetParams)
            lockBtn?.text = "MOVE"
        } else {
            isTargetLocked = false
            isFloatShootPressed = false
            cachedGestureValid = false

            tv.visibility = View.VISIBLE
            targetParams.flags = targetParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            safeUpdateLayout(tv, targetParams)
            lockBtn?.text = "LOCK"
        }

        updateFloatShootAppearance()
        updateBadge()
    }

    private fun doesViewCoverPoint(view: View?, x: Float, y: Float): Boolean {
        if (view == null || view.visibility != View.VISIBLE || !view.isAttachedToWindow) return false
        view.getLocationOnScreen(locArray)
        val left = locArray[0] - overlapPadPx
        val top = locArray[1] - overlapPadPx
        val right = locArray[0] + view.width + overlapPadPx
        val bottom = locArray[1] + view.height + overlapPadPx
        return x >= left && x <= right && y >= top && y <= bottom
    }

    private fun setWindowTouchable(
        view: View,
        params: WindowManager.LayoutParams,
        touchable: Boolean
    ): Boolean {
        val currentlyTouchable =
            (params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
        if (currentlyTouchable == touchable) return false
        params.flags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (view.isAttachedToWindow) {
            safeUpdateLayout(view, params)
        }
        return true
    }

    private fun fireShot() {
        val tv = targetView ?: return
        if (isFiring) return

        val cx: Float
        val cy: Float
        if (isTargetLocked) {
            cx = lockedCenterX
            cy = lockedCenterY
        } else {
            tv.getLocationOnScreen(locArray)
            cx = (locArray[0] + tv.width / 2f).coerceAtLeast(1f)
            cy = (locArray[1] + tv.height / 2f).coerceAtLeast(1f)
        }

        val floatOverlaps = doesViewCoverPoint(floatShootView, cx, cy)
        val barOverlaps = doesViewCoverPoint(controlView, cx, cy)
        val needsDelay = !isTargetLocked || floatOverlaps || barOverlaps

        val gesture = if (isTargetLocked && cachedGestureValid) {
            cachedGesture ?: rebuildCachedGesture(cx, cy)
        } else {
            rebuildCachedGesture(cx, cy)
        }

        isFiring = true
        isFloatShootPressed = false
        clearBadgeFlash()

        if (!needsDelay) {
            // Fast path: dispatch immediately with zero WindowManager layout calls beforehand
            dispatchPreparedGesture(gesture)
            updateFiringUi()
            return
        }

        if (!isTargetLocked) {
            tv.visibility = View.GONE
            targetParams.flags = targetParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            safeUpdateLayout(tv, targetParams)
        }
        if (floatOverlaps) {
            restoreFloatTouchAfterShot = floatShootView?.let { setWindowTouchable(it, floatShootParams, false) } == true
        }
        if (barOverlaps) {
            restoreBarTouchAfterShot = controlView?.let { setWindowTouchable(it, controlParams, false) } == true
        }
        updateFiringUi()

        val runnable = Runnable {
            pendingShotRunnable = null
            if (targetView == null) {
                finishShotState()
                return@Runnable
            }
            dispatchPreparedGesture(gesture)
        }
        pendingShotRunnable = runnable
        mainHandler.postDelayed(runnable, FALLBACK_DISPATCH_DELAY_MS)
    }

    private fun dispatchPreparedGesture(gesture: GestureDescription) {
        shotDispatchStartNs = SystemClock.elapsedRealtimeNanos()
        val accepted = dispatchGesture(gesture, gestureCallback, gestureHandler)
        if (!accepted) {
            flashBadge("REJ", COLOR_RED, ERR_FLASH_MS)
            finishShotState()
        }
    }

    private fun finishShotState() {
        isFiring = false
        isFloatShootPressed = false

        if (restoreFloatTouchAfterShot) {
            restoreFloatTouchAfterShot = false
            floatShootView?.let { setWindowTouchable(it, floatShootParams, true) }
        }
        if (restoreBarTouchAfterShot) {
            restoreBarTouchAfterShot = false
            controlView?.let { setWindowTouchable(it, controlParams, true) }
        }
        if (!isTargetLocked) {
            targetView?.let { tv ->
                tv.visibility = View.VISIBLE
                targetParams.flags = targetParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                safeUpdateLayout(tv, targetParams)
            }
        }

        shootBtnBgDrawable.setColor(COLOR_GREEN)
        updateFloatShootAppearance()
        updateBadge()
    }

    private fun cancelPendingShot() {
        pendingShotRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingShotRunnable = null
        clearBadgeFlash()
        isFiring = false
        isFloatShootPressed = false
        restoreFloatTouchAfterShot = false
        restoreBarTouchAfterShot = false
    }

    private fun updateFiringUi() {
        shootBtnBgDrawable.setColor(COLOR_AMBER)
        updateFloatShootAppearance()
        updateBadge()
    }

    private fun updateFloatShootAppearance() {
        val fs = floatShootView ?: return
        when {
            isFiring -> {
                floatShootBgDrawable.setColor(COLOR_FLOAT_FIRING)
                floatShootBgDrawable.setStroke(stroke1Px, COLOR_FLOAT_FIRING_STROKE)
                fs.text = if (isHoldMode) "HOLD" else "TAP"
            }
            !isTargetLocked -> {
                floatShootBgDrawable.setColor(COLOR_FLOAT_UNLOCKED)
                floatShootBgDrawable.setStroke(stroke2Px, COLOR_FLOAT_UNLOCKED_STROKE, dashLenPx, dashGapPx)
                fs.text = "✛ SHOOT"
            }
            isFloatShootPressed -> {
                floatShootBgDrawable.setColor(COLOR_FLOAT_PRESSED)
                floatShootBgDrawable.setStroke(stroke1Px, Color.WHITE)
                fs.text = "SHOOT"
            }
            else -> {
                floatShootBgDrawable.setColor(COLOR_FLOAT_LOCKED)
                floatShootBgDrawable.setStroke(stroke1Px, COLOR_PILL_STROKE)
                fs.text = "SHOOT"
            }
        }
        if (fs.background !== floatShootBgDrawable) {
            fs.background = floatShootBgDrawable
        }
    }

    private fun flashBadge(text: String, color: Int, durationMs: Long) {
        mainHandler.removeCallbacks(clearFlashAction)
        badgeFlashText = text
        badgeFlashColor = color
        clearFlashRunnable = clearFlashAction
        mainHandler.postDelayed(clearFlashAction, durationMs)
    }

    private fun clearBadgeFlash() {
        clearFlashRunnable?.let { mainHandler.removeCallbacks(it) }
        clearFlashRunnable = null
        badgeFlashText = null
    }

    private fun updateBadge() {
        val badge = autoBadge ?: return
        val flashText = badgeFlashText
        val label: String
        val color: Int
        when {
            isFiring -> {
                label = if (isHoldMode) "HOLD" else "TAP"
                color = COLOR_AMBER
            }
            flashText != null -> {
                label = flashText
                color = badgeFlashColor
            }
            isTargetLocked -> {
                label = "READY"
                color = COLOR_GREEN
            }
            else -> {
                label = "ALIGN"
                color = COLOR_SKY
            }
        }
        badge.text = label
        pillBgDrawable.setColor(color)
        pillBgDrawable.cornerRadius = if (isCollapsed) pillCornerCollapsedPx else pillCornerExpandedPx
        if (isCollapsed) {
            pillBgDrawable.setStroke(stroke1Px, COLOR_PILL_STROKE)
        } else {
            pillBgDrawable.setStroke(0, Color.TRANSPARENT)
        }
    }

    private fun updatePresetButtons() {
        for (preset in ShotPreset.entries) {
            val btn = presetButtons[preset] ?: continue
            val bg = presetBgDrawables[preset] ?: continue
            val isSelected = preset == activePreset
            btn.setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
            bg.setColor(if (isSelected) COLOR_PURPLE else COLOR_SLATE)
            if (isSelected) {
                bg.setStroke(stroke1Px, COLOR_PURPLE_STROKE)
            } else {
                bg.setStroke(0, Color.TRANSPARENT)
            }
        }
    }

    private fun makeOverlayParams(width: Int, height: Int, x: Int, y: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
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

    private fun makeSmallButton(label: String, color: Int, onClick: () -> Unit): Button =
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
                setColor(color)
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

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private inner class TargetCrosshairView(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = COLOR_TARGET_FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = COLOR_TARGET_RING
        }
        private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = Color.WHITE
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f - dp(2)
            if (r <= 0f) return
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)
            val cross = dp(7).toFloat()
            canvas.drawLine(cx - cross, cy, cx + cross, cy, crossPaint)
            canvas.drawLine(cx, cy - cross, cx, cy + cross, crossPaint)
        }
    }
}
