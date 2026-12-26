package com.shottimer.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQ_MEDIA_PROJECTION = 2001
        private const val REQ_NOTIFICATIONS = 2002
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var statusText: TextView
    private lateinit var captureStatusText: TextView
    private lateinit var captureBtn: Button
    private lateinit var probeInput: EditText
    private lateinit var thresholdInput: EditText

    private val presetInputs = mutableMapOf<ShotTimerService.ShotPreset, EditText>()
    private val presetActiveButtons = mutableMapOf<ShotTimerService.ShotPreset, Button>()
    private var activePreset = ShotTimerService.ShotPreset.MID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences(ShotTimerService.PREFS_NAME, MODE_PRIVATE)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.parseColor("#0F1115"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(36))
        }

        val title = TextView(this).apply {
            text = "ShotTimer"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        root.addView(title)

        statusText = TextView(this).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(statusText)

        captureStatusText = TextView(this).apply {
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(18))
        }
        root.addView(captureStatusText)

        val accessBtn = makeButton("1. Open Accessibility Settings", "#2563EB") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        root.addView(accessBtn, lpBottom(8))

        val hint = TextView(this).apply {
            text = "Android 13–15 tip: if ShotTimer is greyed out, go to Settings → Apps → ShotTimer → ⋮ → Allow restricted settings."
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, 0, 0, dp(14))
        }
        root.addView(hint)

        captureBtn = makeButton("2. Start Screen Capture (Auto Mode)", "#7C3AED") {
            if (ProjectionService.isRunning) {
                stopService(
                    Intent(this, ProjectionService::class.java).apply {
                        action = ProjectionService.ACTION_STOP
                    }
                )
                captureBtn.postDelayed({ updateStatusTexts() }, 250L)
            } else {
                requestCaptureFlow()
            }
        }
        root.addView(captureBtn, lpBottom(20))

        val sectionLabel = TextView(this).apply {
            text = "Shot Presets (ms, 20–5000)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(4))
        }
        root.addView(sectionLabel)

        val sectionHint = TextView(this).apply {
            text = "In-game -10 / -1 / +1 / +10 buttons automatically save to the active preset."
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(sectionHint)

        for (preset in ShotTimerService.ShotPreset.entries) {
            val label = TextView(this).apply {
                text = preset.displayName
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#D1D5DB"))
                setPadding(0, 0, 0, dp(6))
            }
            root.addView(label)

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val input = makeNumberInput()
            presetInputs[preset] = input
            row.addView(
                input,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            )

            val useBtn = makeButton("Use", "#374151") {
                saveSettings(selectPreset = preset)
            }.apply {
                setPadding(dp(8), dp(12), dp(8), dp(12))
            }
            presetActiveButtons[preset] = useBtn
            row.addView(
                useBtn,
                LinearLayout.LayoutParams(dp(88), LinearLayout.LayoutParams.WRAP_CONTENT)
            )

            root.addView(row, lpBottom(12))
        }

        val detectHeader = TextView(this).apply {
            text = "Auto Meter Detection"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(10), 0, dp(6))
        }
        root.addView(detectHeader)

        val detectRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val probeCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        probeCol.addView(makeSmallLabel("Probe Wait (ms, 60–220)"))
        probeInput = makeNumberInput()
        probeCol.addView(probeInput)
        detectRow.addView(
            probeCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10)
            }
        )

        val threshCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        threshCol.addView(makeSmallLabel("Change Threshold (%, 15–85)"))
        thresholdInput = makeNumberInput()
        threshCol.addView(thresholdInput)
        detectRow.addView(
            threshCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )

        root.addView(detectRow, lpBottom(16))

        val saveBtn = makeButton("Save Settings", "#16A34A") {
            saveSettings(selectPreset = null)
        }
        root.addView(saveBtn, lpBottom(20))

        val toggleBtn = makeButton("3. Show / Hide Floating Overlay", "#374151") {
            val svc = ShotTimerService.instance
            if (svc == null) {
                Toast.makeText(this, "Enable ShotTimer in Accessibility Settings first", Toast.LENGTH_SHORT).show()
            } else {
                svc.toggleOverlay()
            }
        }
        root.addView(toggleBtn, lpBottom(10))

        val resetBtn = makeButton("Reset TIRO, METER & Bar Positions", "#1F242D") {
            val svc = ShotTimerService.instance
            if (svc == null) {
                prefs.edit()
                    .remove(ShotTimerService.KEY_TARGET_X)
                    .remove(ShotTimerService.KEY_TARGET_Y)
                    .remove(ShotTimerService.KEY_METER_X)
                    .remove(ShotTimerService.KEY_METER_Y)
                    .remove(ShotTimerService.KEY_BAR_X)
                    .remove(ShotTimerService.KEY_BAR_Y)
                    .apply()
                Toast.makeText(this, "Saved positions cleared", Toast.LENGTH_SHORT).show()
            } else {
                svc.resetPositions()
                Toast.makeText(this, "Positions reset to game layout", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(resetBtn)

        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        updateStatusTexts()
        loadSettingsIntoUi()
    }

    private fun updateStatusTexts() {
        val active = ShotTimerService.instance != null
        statusText.text = if (active) "Accessibility Service: ACTIVE" else "Accessibility Service: OFF"
        statusText.setTextColor(Color.parseColor(if (active) "#22C55E" else "#EF4444"))

        val cap = ProjectionService.isRunning
        captureStatusText.text = if (cap) "Screen Capture: ACTIVE" else "Screen Capture: OFF"
        captureStatusText.setTextColor(Color.parseColor(if (cap) "#22C55E" else "#F59E0B"))

        captureBtn.text = if (cap) "Stop Screen Capture" else "2. Start Screen Capture (Auto Mode)"
        captureBtn.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (cap) "#DC2626" else "#7C3AED"))
            cornerRadius = dp(10).toFloat()
        }
    }

    private fun requestCaptureFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            return
        }
        launchMediaProjectionPrompt()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS) {
            launchMediaProjectionPrompt()
        }
    }

    private fun launchMediaProjectionPrompt() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_MEDIA_PROJECTION) return

        if (resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, ProjectionService::class.java).apply {
                action = ProjectionService.ACTION_START
                putExtra(ProjectionService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ProjectionService.EXTRA_RESULT_DATA, data)
            }
            startForegroundService(intent)
            captureBtn.postDelayed({ updateStatusTexts() }, 400L)
            Toast.makeText(this, "Screen capture started — open your game!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Screen capture cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadSettingsIntoUi() {
        activePreset = ShotTimerService.ShotPreset.fromKey(
            prefs.getString(ShotTimerService.KEY_ACTIVE_PRESET, null)
        )
        for (preset in ShotTimerService.ShotPreset.entries) {
            val ms = ShotTimerService.readPresetDuration(prefs, preset)
            presetInputs[preset]?.setText(ms.toString())
        }
        val probe = prefs.getLong(ShotTimerService.KEY_PROBE_MS, 120L).coerceIn(60L, 220L)
        val thresh = prefs.getInt(ShotTimerService.KEY_THRESHOLD_PCT, 40).coerceIn(15, 85)
        probeInput.setText(probe.toString())
        thresholdInput.setText(thresh.toString())
        updatePresetActiveButtons()
    }

    private fun saveSettings(selectPreset: ShotTimerService.ShotPreset?) {
        val parsedValues = mutableMapOf<ShotTimerService.ShotPreset, Long>()
        for (preset in ShotTimerService.ShotPreset.entries) {
            val raw = presetInputs[preset]?.text?.toString()?.trim()
            val value = raw?.toLongOrNull()?.coerceIn(20L, 5000L)
            if (value == null) {
                Toast.makeText(this, "Enter a valid ms value for ${preset.displayName}", Toast.LENGTH_SHORT).show()
                return
            }
            parsedValues[preset] = value
        }

        val probe = probeInput.text?.toString()?.trim()?.toLongOrNull()?.coerceIn(60L, 220L)
        if (probe == null) {
            Toast.makeText(this, "Enter a valid probe wait (60–220 ms)", Toast.LENGTH_SHORT).show()
            return
        }

        val thresh = thresholdInput.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(15, 85)
        if (thresh == null) {
            Toast.makeText(this, "Enter a valid threshold (15–85 %)", Toast.LENGTH_SHORT).show()
            return
        }

        val editor = prefs.edit()
        for ((preset, value) in parsedValues) {
            editor.putLong(preset.key, value)
            presetInputs[preset]?.setText(value.toString())
        }
        editor.putLong(ShotTimerService.KEY_PROBE_MS, probe)
        editor.putInt(ShotTimerService.KEY_THRESHOLD_PCT, thresh)
        probeInput.setText(probe.toString())
        thresholdInput.setText(thresh.toString())

        if (selectPreset != null) {
            activePreset = selectPreset
            editor.putString(ShotTimerService.KEY_ACTIVE_PRESET, selectPreset.key)
        }

        val activeMs = parsedValues[activePreset] ?: activePreset.defaultMs
        editor.putLong(ShotTimerService.KEY_DURATION_MS, activeMs)
        editor.apply()

        ShotTimerService.instance?.syncFromPrefs()
        updatePresetActiveButtons()

        val msg = if (selectPreset != null) {
            "Switched to ${selectPreset.displayName} ($activeMs ms)"
        } else {
            "Settings saved"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun updatePresetActiveButtons() {
        for (preset in ShotTimerService.ShotPreset.entries) {
            val btn = presetActiveButtons[preset] ?: continue
            val isSelected = preset == activePreset
            btn.text = if (isSelected) "ACTIVE" else "Use"
            btn.setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (isSelected) "#7C3AED" else "#374151"))
                cornerRadius = dp(10).toFloat()
                if (isSelected) {
                    setStroke(dp(1), Color.parseColor("#C4B5FD"))
                }
            }
        }
    }

    private fun makeSmallLabel(textValue: String): TextView =
        TextView(this).apply {
            text = textValue
            textSize = 12f
            setTextColor(Color.parseColor("#D1D5DB"))
            setPadding(0, 0, 0, dp(6))
        }

    private fun makeNumberInput(): EditText =
        EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F242D"))
                cornerRadius = dp(10).toFloat()
            }
        }

    private fun makeButton(label: String, hexColor: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexColor))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { onClick() }
        }

    private fun lpBottom(dpBottom: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(dpBottom)
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}
