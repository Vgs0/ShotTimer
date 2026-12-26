package com.shottimer.app

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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

    private lateinit var prefs: SharedPreferences
    private lateinit var statusText: TextView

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
            setPadding(0, dp(8), 0, dp(20))
        }
        root.addView(statusText)

        val accessBtn = makeButton("1. Open Accessibility Settings", "#2563EB") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        root.addView(accessBtn, lpBottom(10))

        val hint = TextView(this).apply {
            text = "Android 13–15 tip: if ShotTimer is greyed out, go to Settings → Apps → ShotTimer → ⋮ → Allow restricted settings."
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, 0, 0, dp(22))
        }
        root.addView(hint)

        val sectionLabel = TextView(this).apply {
            text = "Shot Presets (ms, 20–5000)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(4))
        }
        root.addView(sectionLabel)

        val sectionHint = TextView(this).apply {
            text = "Adjusting -10 / -1 / +1 / +10 in the floating bar automatically updates the active preset."
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, 0, 0, dp(14))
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

            val input = EditText(this).apply {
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
            presetInputs[preset] = input
            row.addView(
                input,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            )

            val useBtn = makeButton("Use", "#374151") {
                saveAllPresets(selectPreset = preset)
            }.apply {
                setPadding(dp(8), dp(12), dp(8), dp(12))
            }
            presetActiveButtons[preset] = useBtn
            row.addView(
                useBtn,
                LinearLayout.LayoutParams(dp(88), LinearLayout.LayoutParams.WRAP_CONTENT)
            )

            root.addView(row, lpBottom(14))
        }

        val saveBtn = makeButton("Save Presets", "#16A34A") {
            saveAllPresets(selectPreset = null)
        }
        root.addView(saveBtn, lpBottom(24))

        val toggleBtn = makeButton("2. Show / Hide Floating Overlay", "#374151") {
            val svc = ShotTimerService.instance
            if (svc == null) {
                Toast.makeText(this, "Enable ShotTimer in Accessibility Settings first", Toast.LENGTH_SHORT).show()
            } else {
                svc.toggleOverlay()
            }
        }
        root.addView(toggleBtn, lpBottom(12))

        val resetBtn = makeButton("Reset Target & Bar Position", "#1F242D") {
            val svc = ShotTimerService.instance
            if (svc == null) {
                prefs.edit()
                    .remove(ShotTimerService.KEY_TARGET_X)
                    .remove(ShotTimerService.KEY_TARGET_Y)
                    .remove(ShotTimerService.KEY_BAR_X)
                    .remove(ShotTimerService.KEY_BAR_Y)
                    .apply()
                Toast.makeText(this, "Saved positions cleared", Toast.LENGTH_SHORT).show()
            } else {
                svc.resetPositions()
                Toast.makeText(this, "Positions reset", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(resetBtn)

        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        val active = ShotTimerService.instance != null
        statusText.text = if (active) "Service: ACTIVE" else "Service: OFF"
        statusText.setTextColor(Color.parseColor(if (active) "#22C55E" else "#EF4444"))
        loadPresetsIntoUi()
    }

    private fun loadPresetsIntoUi() {
        activePreset = ShotTimerService.ShotPreset.fromKey(
            prefs.getString(ShotTimerService.KEY_ACTIVE_PRESET, null)
        )
        for (preset in ShotTimerService.ShotPreset.entries) {
            val ms = ShotTimerService.readPresetDuration(prefs, preset)
            presetInputs[preset]?.setText(ms.toString())
        }
        updatePresetActiveButtons()
    }

    private fun saveAllPresets(selectPreset: ShotTimerService.ShotPreset?) {
        val parsedValues = mutableMapOf<ShotTimerService.ShotPreset, Long>()
        for (preset in ShotTimerService.ShotPreset.entries) {
            val raw = presetInputs[preset]?.text?.toString()?.trim()
            val value = raw?.toLongOrNull()?.coerceIn(20L, 5000L)
            if (value == null) {
                Toast.makeText(
                    this,
                    "Enter a valid number (ms) for ${preset.displayName}",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            parsedValues[preset] = value
        }

        val editor = prefs.edit()
        for ((preset, value) in parsedValues) {
            editor.putLong(preset.key, value)
            presetInputs[preset]?.setText(value.toString())
        }

        if (selectPreset != null) {
            activePreset = selectPreset
            editor.putString(ShotTimerService.KEY_ACTIVE_PRESET, selectPreset.key)
        }

        val activeMs = parsedValues[activePreset] ?: activePreset.defaultMs
        editor.putLong(ShotTimerService.KEY_DURATION_MS, activeMs)
        editor.apply()

        ShotTimerService.instance?.syncFromPrefs()
        updatePresetActiveButtons()

        val message = if (selectPreset != null) {
            "Switched to ${selectPreset.displayName} ($activeMs ms)"
        } else {
            "Presets saved"
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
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
