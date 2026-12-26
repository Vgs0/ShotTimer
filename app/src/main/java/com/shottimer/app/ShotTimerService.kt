package com.shottimer.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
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
        THREE_PT("preset_3pt_ms", "3PT", "3PT", 480L),
        MID("preset_mid_ms", "Mid", "Mid", 480L),
        FREE_THROW("preset_ft_ms", "Free Throw", "Free Throw", 480L);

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
        const val KEY_AUTO_MODE = "auto_mode"
        const val KEY_PROBE_MS = "probe_ms"
        const val KEY_THRESHOLD_PCT = "threshold_pct"

        const val KEY_TARGET_X = "target_x"
        const val KEY_TARGET_Y = "target_y"
        const val KEY_METER_X = "meter_x"
        const val KEY_METER_Y = "meter_y"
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

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var windowManager: WindowManager

    private var controlView: LinearLayout? = null
    private var targetView: FrameLayout? = null
    private var targetLabel: TextView? = null
    private var meterView: FrameLayout? = null
    private var meterLabel: TextView? = null

    private lateinit var controlParams: WindowManager.LayoutParams
    private lateinit var targetParams: WindowManager.LayoutParams
    private lateinit var meterParams: WindowManager.LayoutParams

    private var msText: TextView? = null
    private var statusBadge: TextView? = null
    private var modeBtn: Button? = null
    private var autoBtn: Button? = null
    private var lockBtn: Button? = null
    private var shootBtn: Button? = null
    private val presetButtons = mutableMapOf<ShotPreset, Button>()

    private val presetDurations = mutableMapOf<ShotPreset, Long>()
    private var activePreset = ShotPreset.MID
    private var durationMs = 480L
    private var probeMs = 120L
    private var thresholdPct = 40
    private var isHoldMode = true
    private var isAutoMode = true
    private var isTargetLocked = false
    private var isFiring = false

    private val safetyResetRunnable = Runnable {
        if (isFiring) {
            finishFire()
            setBadge("RST", "#F59E0B")
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        loadSettingsFromPrefs()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        instance = this
        showOverlay()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.postDelayed({ refreshMeterRoi() }, 150L)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Unused — gesture-only service
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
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
        loadSettingsFromPrefs()
        msText?.text = "$durationMs ms"
        updatePresetButtons()
        updateAutoButton()
        updateOverlayVisualsAndTouchability()
    }

    fun onProjectionStateChanged() {
        updateAutoButton()
        updateOverlayVisualsAndTouchability()
        if (ProjectionService.isRunning) {
            refreshMeterRoi()
            setBadge("CAP OK", "#22C55E")
        } else {
            setBadge("NO CAP", "#F59E0B")
        }
    }

    fun refreshMeterRoi() {
        val mv = meterView ?: run {
            ProjectionService.setMeterRoi(null)
            return
        }
        mv.post {
            val view = meterView ?: return@post
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            if (view.width > 4 && view.height > 4) {
                ProjectionService.setMeterRoi(
                    Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
                )
            }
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
        val (w, h) = getScreenSize()
        val targetSize = dp(68)
        val meterW = (w * 0.22f).toInt().coerceAtLeast(dp(100))
        val meterH = (h * 0.052f).toInt().coerceAtLeast(dp(18))

        val tx = (w * 0.915f - targetSize / 2f).toInt().coerceAtLeast(0)
        val ty = (h * 0.715f - targetSize / 2f).toInt().coerceAtLeast(0)
        val mx = (w * 0.39f).toInt().coerceAtLeast(0)
        val my = (h * 0.785f).toInt().coerceAtLeast(0)
        val bx = (w * 0.26f).toInt().coerceAtLeast(dp(8))
        val by = dp(8)

        prefs.edit()
            .putInt(KEY_TARGET_X, tx)
            .putInt(KEY_TARGET_Y, ty)
            .putInt(KEY_METER_X, mx)
            .putInt(KEY_METER_Y, my)
            .putInt(KEY_BAR_X, bx)
            .putInt(KEY_BAR_Y, by)
            .apply()

        targetView?.let { tv ->
            targetParams.x = tx
            targetParams.y = ty
            safeUpdateLayout(tv, targetParams)
        }
        meterView?.let { mv ->
            meterParams.x = mx
            meterParams.y = my
            meterParams.width = meterW
            meterParams.height = meterH
            safeUpdateLayout(mv, meterParams)
        }
        controlView?.let { cv ->
            controlParams.x = bx
            controlParams.y = by
            safeUpdateLayout(cv, controlParams)
        }
        refreshMeterRoi()
    }

    private fun loadSettingsFromPrefs() {
        activePreset = ShotPreset.fromKey(prefs.getString(KEY_ACTIVE_PRESET, null))
        for (preset in ShotPreset.entries) {
            presetDurations[preset] = readPresetDuration(prefs, preset)
        }
        durationMs = presetDurations[activePreset] ?: activePreset.defaultMs
        probeMs = prefs.getLong(KEY_PROBE_MS, 120L).coerceIn(60L, 220L)
        thresholdPct = prefs.getInt(KEY_THRESHOLD_PCT, 40).coerceIn(15, 85)
        isHoldMode = prefs.getBoolean(KEY_IS_HOLD_MODE, true)
        isAutoMode = prefs.getBoolean(KEY_AUTO_MODE, true)
    }

    private fun showOverlay() {
        if (controlView != null) return

        val (w, h) = getScreenSize()
        val targetSize = dp(68)
        val meterW = (w * 0.22f).toInt().coerceAtLeast(dp(100))
        val meterH = (h * 0.052f).toInt().coerceAtLeast(dp(18))

        val defaultTx = (w * 0.915f - targetSize / 2f).toInt().coerceAtLeast(0)
        val defaultTy = (h * 0.715f - targetSize / 2f).toInt().coerceAtLeast(0)
        val defaultMx = (w * 0.39f).toInt().coerceAtLeast(0)
        val defaultMy = (h * 0.785f).toInt().coerceAtLeast(0)
        val defaultBx = (w * 0.26f).toInt().coerceAtLeast(dp(8))
        val defaultBy = dp(8)

        val tx = prefs.getInt(KEY_TARGET_X, defaultTx)
        val ty = prefs.getInt(KEY_TARGET_Y, defaultTy)
        val mx = prefs.getInt(KEY_METER_X, defaultMx)
        val my = prefs.getInt(KEY_METER_Y, defaultMy)
        val bx = prefs.getInt(KEY_BAR_X, defaultBx)
        val by = prefs.getInt(KEY_BAR_Y, defaultBy)

        isTargetLocked = false

        // 1. Meter detector rectangle (aligned over the gray-backed green bar)
        meterParams = makeOverlayParams(meterW, meterH, mx, my, touchable = true)
        val mLabel = TextView(this).apply {
            text = "METER"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        meterLabel = mLabel

        val meter = FrameLayout(this).apply {
            addView(
                mLabel,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }
        meter.setOnTouchListener(
            makeDragListener(
                meter,
                meterParams,
                onSave = { x, y ->
                    prefs.edit().putInt(KEY_METER_X, x).putInt(KEY_METER_Y, y).apply()
                    refreshMeterRoi()
                },
                canDrag = { !isTargetLocked }
            )
        )
        meterView = meter

        // 2. Smart TIRO button overlay (drags when unlocked, intercepts taps when locked + AUTO + capture active)
        targetParams = makeOverlayParams(targetSize, targetSize, tx, ty, touchable = true)
        val tLabel = TextView(this).apply {
            text = "TIRO"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        targetLabel = tLabel

        val target = FrameLayout(this).apply {
            addView(
                tLabel,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }
        target.setOnTouchListener(makeTargetTouchListener(target))
        targetView = target

        // 3. Compact floating control bar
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

        // Top row: drag, AUTO toggle, HOLD/TAP, ms readout, status badge, LOCK/MOVE, close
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

        autoBtn = makeSmallButton("AUTO", "#7C3AED") {
            isAutoMode = !isAutoMode
            prefs.edit().putBoolean(KEY_AUTO_MODE, isAutoMode).apply()
            updateAutoButton()
            updateOverlayVisualsAndTouchability()
        }
        topRow.addView(autoBtn, smallLp(4))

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

        statusBadge = TextView(this).apply {
            text = if (ProjectionService.isRunning) "CAP OK" else "NO CAP"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (ProjectionService.isRunning) "#22C55E" else "#F59E0B"))
            setPadding(dp(4), 0, dp(6), 0)
        }
        topRow.addView(statusBadge)

        lockBtn = makeSmallButton("LOCK", "#D97706") {
            isTargetLocked = !isTargetLocked
            lockBtn?.text = if (isTargetLocked) "MOVE" else "LOCK"
            updateOverlayVisualsAndTouchability()
            refreshMeterRoi()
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
            ).apply { bottomMargin = dp(5) }
        )

        // Second row: presets + fine-tune + manual SHOOT
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        presetButtons.clear()
        for (preset in ShotPreset.entries) {
            val btn = makeSmallButton(preset.overlayLabel, "#374151") {
                selectPreset(preset)
            }.apply {
                setPadding(dp(7), dp(5), dp(7), dp(5))
            }
            presetButtons[preset] = btn
            bottomRow.addView(btn, smallLp(3))
        }
        updatePresetButtons()

        val steps = listOf("-10" to -10L, "-1" to -1L, "+1" to 1L, "+10" to 10L)
        for ((label, delta) in steps) {
            bottomRow.addView(
                makeSmallButton(label, "#374151") { applyDuration(durationMs + delta) }.apply {
                    setPadding(dp(6), dp(5), dp(6), dp(5))
                },
                smallLp(3)
            )
        }

        shootBtn = makeSmallButton("SHOOT", "#16A34A") {
            fireShot(useAutoDetect = false, baseline = null)
        }.apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setTypeface(null, Typeface.BOLD)
        }
        bottomRow.addView(shootBtn, smallLp(0))

        bar.addView(bottomRow)
        controlView = bar

        windowManager.addView(meter, meterParams)
        windowManager.addView(target, targetParams)
        windowManager.addView(bar, controlParams)

        updateAutoButton()
        updateOverlayVisualsAndTouchability()
        refreshMeterRoi()
    }

    private fun hideOverlay() {
        mainHandler.removeCallbacks(safetyResetRunnable)
        ProjectionService.setMeterRoi(null)

        listOf(meterView, targetView, controlView).forEach { view ->
            view?.let {
                try {
                    windowManager.removeView(it)
                } catch (_: Exception) {
                }
            }
        }
        meterView = null
        meterLabel = null
        targetView = null
        targetLabel = null
        controlView = null
        msText = null
        statusBadge = null
        modeBtn = null
        autoBtn = null
        lockBtn = null
        shootBtn = null
        presetButtons.clear()
        isFiring = false
    }

    private fun updateAutoButton() {
        val btn = autoBtn ?: return
        val ready = isAutoMode && ProjectionService.isRunning
        btn.text = if (isAutoMode) "AUTO" else "MAN"
        btn.background = GradientDrawable().apply {
            setColor(
                Color.parseColor(
                    when {
                        ready -> "#7C3AED"
                        isAutoMode -> "#6B7280"
                        else -> "#374151"
                    }
                )
            )
            cornerRadius = dp(6).toFloat()
        }
    }

    private fun updatePresetButtons() {
        for (preset in ShotPreset.entries) {
            val btn = presetButtons[preset] ?: continue
            val isSelected = preset == activePreset
            btn.setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isSelected) "#2563EB" else "#374151"))
                cornerRadius = dp(6).toFloat()
                if (isSelected) {
                    setStroke(dp(1), Color.parseColor("#93C5FD"))
                }
            }
        }
    }

    private fun shouldInterceptTiro(): Boolean =
        isTargetLocked && isAutoMode && ProjectionService.isRunning && !isFiring

    private fun updateOverlayVisualsAndTouchability() {
        // Meter box: cyan & draggable when unlocked; completely invisible & pass-through when locked
        meterView?.let { mv ->
            val touchable = !isTargetLocked
            meterParams.flags = if (touchable) {
                meterParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            } else {
                meterParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            if (isTargetLocked) {
                mv.alpha = 0f
                meterLabel?.visibility = View.INVISIBLE
            } else {
                mv.alpha = 1f
                meterLabel?.visibility = View.VISIBLE
                mv.background = GradientDrawable().apply {
                    setColor(Color.parseColor("#4406B6D4"))
                    cornerRadius = dp(4).toFloat()
                    setStroke(dp(2), Color.parseColor("#06B6D4"))
                }
            }
            safeUpdateLayout(mv, meterParams)
        }

        // Target circle: green & draggable when unlocked; invisible tap catcher when locked + AUTO + CAP
        targetView?.let { tv ->
            val touchable = !isTargetLocked || shouldInterceptTiro()
            targetParams.flags = if (touchable) {
                targetParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            } else {
                targetParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }

            if (!isTargetLocked) {
                tv.alpha = 1f
                targetLabel?.visibility = View.VISIBLE
                tv.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#4422C55E"))
                    setStroke(dp(2), Color.parseColor("#22C55E"))
                }
            } else if (isAutoMode && ProjectionService.isRunning) {
                // Keep alpha = 1f with near-zero ARGB fill so Android always delivers touches
                tv.alpha = 1f
                targetLabel?.visibility = View.INVISIBLE
                tv.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(1, 0, 0, 0))
                    setStroke(dp(1), Color.argb(38, 255, 255, 255))
                }
            } else {
                tv.alpha = 0f
                targetLabel?.visibility = View.INVISIBLE
            }
            safeUpdateLayout(tv, targetParams)
        }
    }

    private fun makeTargetTouchListener(view: View): View.OnTouchListener {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var pendingTap = false
        var baseline: ProjectionService.MeterSample? = null

        return View.OnTouchListener { _, event ->
            if (!isTargetLocked) {
                // Drag mode
                when (event.action) {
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
                        safeUpdateLayout(view, targetParams)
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
            } else if (shouldInterceptTiro()) {
                // Transparent smart intercept mode
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        baseline = ProjectionService.latestMeterSample()
                        pendingTap = true
                        true
                    }
                    MotionEvent.ACTION_MOVE -> pendingTap
                    MotionEvent.ACTION_UP -> {
                        if (!pendingTap) return@OnTouchListener false
                        pendingTap = false
                        val snap = baseline
                        baseline = null
                        fireShot(useAutoDetect = true, baseline = snap)
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        pendingTap = false
                        baseline = null
                        false
                    }
                    else -> false
                }
            } else {
                false
            }
        }
    }

    private fun setTargetTouchableImmediate(touchable: Boolean) {
        val tv = targetView ?: return
        targetParams.flags = if (touchable) {
            targetParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            targetParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        safeUpdateLayout(tv, targetParams)
    }

    private fun fireShot(useAutoDetect: Boolean, baseline: ProjectionService.MeterSample?) {
        val tv = targetView ?: return
        if (isFiring) return

        val loc = IntArray(2)
        tv.getLocationOnScreen(loc)
        val cx = (loc[0] + tv.width / 2f).coerceAtLeast(1f)
        val cy = (loc[1] + tv.height / 2f).coerceAtLeast(1f)

        isFiring = true
        setShootButtonColor("#D97706")
        mainHandler.removeCallbacks(safetyResetRunnable)
        mainHandler.postDelayed(safetyResetRunnable, durationMs + 700L)

        // Bypass our own transparent button so dispatchGesture hits the real game button underneath
        setTargetTouchableImmediate(false)

        mainHandler.postDelayed({
            if (!isFiring) return@postDelayed
            val t0 = SystemClock.elapsedRealtime()

            if (!useAutoDetect) {
                dispatchDirectShot(cx, cy)
            } else if (isHoldMode) {
                dispatchAutoHoldShot(cx, cy, t0, baseline)
            } else {
                dispatchAutoTapShot(cx, cy, t0, baseline)
            }
        }, 20L)
    }

    private fun dispatchDirectShot(cx: Float, cy: Float) {
        val gesture = if (isHoldMode) {
            val path = Path().apply { moveTo(cx, cy) }
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
        } else {
            val tapMs = 20L
            val secondStart = durationMs.coerceAtLeast(tapMs + 20L)
            val p1 = Path().apply { moveTo(cx, cy) }
            val p2 = Path().apply { moveTo(cx, cy) }
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p1, 0L, tapMs))
                .addStroke(GestureDescription.StrokeDescription(p2, secondStart, tapMs))
                .build()
        }

        val accepted = dispatchGesture(gesture, finishCallback, mainHandler)
        if (!accepted) finishFire()
    }

    private fun dispatchAutoHoldShot(
        cx: Float,
        cy: Float,
        t0: Long,
        baseline: ProjectionService.MeterSample?
    ) {
        val effectiveProbe = probeMs.coerceAtMost((durationMs - 40L).coerceAtLeast(40L))
        val p1 = Path().apply { moveTo(cx, cy) }
        val stroke1 = GestureDescription.StrokeDescription(p1, 0L, effectiveProbe, true)

        val accepted = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke1).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    val isShooting = evaluateShot(baseline)
                    val elapsed = SystemClock.elapsedRealtime() - t0
                    val contMs = if (isShooting) (durationMs - elapsed).coerceAtLeast(10L) else 1L

                    val p2 = Path().apply { moveTo(cx, cy) }
                    val stroke2 = stroke1.continueStroke(p2, 0L, contMs, false)
                    val ok = dispatchGesture(
                        GestureDescription.Builder().addStroke(stroke2).build(),
                        finishCallback,
                        mainHandler
                    )
                    if (!ok) finishFire()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    finishFire()
                }
            },
            mainHandler
        )

        if (!accepted) finishFire()
    }

    private fun dispatchAutoTapShot(
        cx: Float,
        cy: Float,
        t0: Long,
        baseline: ProjectionService.MeterSample?
    ) {
        val tapMs = 20L
        val effectiveProbe = probeMs.coerceAtMost((durationMs - 40L).coerceAtLeast(40L))
        val p1 = Path().apply { moveTo(cx, cy) }
        val accepted = dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p1, 0L, tapMs))
                .build(),
            null,
            mainHandler
        )

        if (!accepted) {
            finishFire()
            return
        }

        mainHandler.postDelayed({
            if (!isFiring) return@postDelayed
            val isShooting = evaluateShot(baseline)
            if (!isShooting) {
                finishFire()
                return@postDelayed
            }

            val elapsed = SystemClock.elapsedRealtime() - t0
            val waitMore = (durationMs - elapsed).coerceAtLeast(0L)
            mainHandler.postDelayed({
                if (!isFiring) return@postDelayed
                val p2 = Path().apply { moveTo(cx, cy) }
                val ok = dispatchGesture(
                    GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(p2, 0L, tapMs))
                        .build(),
                    finishCallback,
                    mainHandler
                )
                if (!ok) finishFire()
            }, waitMore)
        }, effectiveProbe)
    }

    private fun evaluateShot(baseline: ProjectionService.MeterSample?): Boolean {
        val after = ProjectionService.latestMeterSample()
        if (baseline == null || after == null) {
            setBadge("NO CAP", "#F59E0B")
            return false
        }
        val score = ProjectionService.measureMeterChange(baseline, after)
        val pct = (score * 100f).toInt()
        val isShot = pct >= thresholdPct
        if (isShot) {
            setBadge("SHOT $pct%", "#22C55E")
        } else {
            setBadge("ACT $pct%", "#9CA3AF")
        }
        return isShot
    }

    private val finishCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            finishFire()
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            finishFire()
        }
    }

    private fun finishFire() {
        mainHandler.removeCallbacks(safetyResetRunnable)
        isFiring = false
        setShootButtonColor("#16A34A")
        updateOverlayVisualsAndTouchability()
    }

    private fun setBadge(text: String, hexColor: String) {
        statusBadge?.text = text
        statusBadge?.setTextColor(Color.parseColor(hexColor))
    }

    private fun setShootButtonColor(hexColor: String) {
        shootBtn?.background = GradientDrawable().apply {
            setColor(Color.parseColor(hexColor))
            cornerRadius = dp(6).toFloat()
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            Pair(bounds.width(), bounds.height())
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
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
            textSize = 10.5f
            isSingleLine = true
            maxLines = 1
            setTextColor(Color.WHITE)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(7), dp(5), dp(7), dp(5))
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
