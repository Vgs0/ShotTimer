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
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.EnumMap

class MainActivity : Activity() {

    companion object {
        private const val COLOR_BG = 0xFF0F1115.toInt()
        private const val COLOR_INPUT_BG = 0xFF1F242D.toInt()
        private const val COLOR_BLUE = 0xFF2563EB.toInt()
        private const val COLOR_GREEN = 0xFF16A34A.toInt()
        private const val COLOR_GREEN_TEXT = 0xFF22C55E.toInt()
        private const val COLOR_RED_TEXT = 0xFFEF4444.toInt()
        private const val COLOR_SLATE = 0xFF374151.toInt()
        private const val COLOR_DARK_BTN = 0xFF1F242D.toInt()
        private const val COLOR_PURPLE = 0xFF7C3AED.toInt()
        private const val COLOR_PURPLE_STROKE = 0xFFC4B5FD.toInt()
        private const val COLOR_MUTED = 0xFF9CA3AF.toInt()
        private const val COLOR_LABEL = 0xFFD1D5DB.toInt()
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var statusText: TextView

    private val presetInputs = EnumMap<ShotTimerService.ShotPreset, EditText>(ShotTimerService.ShotPreset::class.java)
    private val presetActiveButtons = EnumMap<ShotTimerService.ShotPreset, Button>(ShotTimerService.ShotPreset::class.java)
    private val presetBtnDrawables = EnumMap<ShotTimerService.ShotPreset, GradientDrawable>(ShotTimerService.ShotPreset::class.java)
    private var activePreset = ShotTimerService.ShotPreset.MID

    private var density = 1f
    private var stroke1Px = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        density = resources.displayMetrics.density
        stroke1Px = dp(1)
        prefs = getSharedPreferences(ShotTimerService.PREFS_NAME, MODE_PRIVATE)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(COLOR_BG)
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
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(20))
        }
        root.addView(statusText)

        root.addView(
            makeButton("1. Open Accessibility Settings", COLOR_BLUE) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            lpBottom(10)
        )

        val hint = TextView(this).apply {
            text = "Android 13–15 tip: if ShotTimer is greyed out, go to Settings → Apps → ShotTimer → ⋮ → Allow restricted settings."
            textSize = 12f
            setTextColor(COLOR_MUTED)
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
            setTextColor(COLOR_MUTED)
            setPadding(0, 0, 0, dp(14))
        }
        root.addView(sectionHint)

        val corner10 = dp(10).toFloat()
        for (preset in ShotTimerService.ShotPreset.entries) {
            val label = TextView(this).apply {
                text = preset.displayName
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(COLOR_LABEL)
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
                    setColor(COLOR_INPUT_BG)
                    cornerRadius = corner10
                }
            }
            presetInputs[preset] = input
            row.addView(
                input,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            )

            val btnDrawable = GradientDrawable().apply {
                setColor(COLOR_SLATE)
                cornerRadius = corner10
            }
            presetBtnDrawables[preset] = btnDrawable

            val useBtn = Button(this).apply {
                text = "Use"
                isAllCaps = false
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(dp(8), dp(12), dp(8), dp(12))
                background = btnDrawable
                setOnClickListener { saveAllPresets(selectPreset = preset) }
            }
            presetActiveButtons[preset] = useBtn
            row.addView(useBtn, LinearLayout.LayoutParams(dp(88), LinearLayout.LayoutParams.WRAP_CONTENT))

            root.addView(row, lpBottom(14))
        }

        root.addView(
            makeButton("Save Presets", COLOR_GREEN) {
                saveAllPresets(selectPreset = null)
            },
            lpBottom(24)
        )

        root.addView(
            makeButton("2. Show / Hide Floating Overlay", COLOR_SLATE) {
                val svc = ShotTimerService.instance
                if (svc == null) {
                    Toast.makeText(this, "Enable ShotTimer in Accessibility Settings first", Toast.LENGTH_SHORT).show()
                } else {
                    svc.toggleOverlay()
                }
            },
            lpBottom(12)
        )

        root.addView(
            makeButton("Reset Target, Shoot Button & Bar", COLOR_DARK_BTN) {
                val svc = ShotTimerService.instance
                if (svc == null) {
                    prefs.edit()
                        .remove(ShotTimerService.KEY_TARGET_X)
                        .remove(ShotTimerService.KEY_TARGET_Y)
                        .remove(ShotTimerService.KEY_FLOAT_SHOOT_X)
                        .remove(ShotTimerService.KEY_FLOAT_SHOOT_Y)
                        .remove(ShotTimerService.KEY_BAR_X)
                        .remove(ShotTimerService.KEY_BAR_Y)
                        .apply()
                    Toast.makeText(this, "Saved positions cleared", Toast.LENGTH_SHORT).show()
                } else {
                    svc.resetPositions()
                    Toast.makeText(this, "Positions reset", Toast.LENGTH_SHORT).show()
                }
            }
        )

        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        val active = ShotTimerService.instance != null
        statusText.text = if (active) "Accessibility Service: ACTIVE" else "Accessibility Service: OFF"
        statusText.setTextColor(if (active) COLOR_GREEN_TEXT else COLOR_RED_TEXT)
        loadPresetsIntoUi()
    }

    private fun loadPresetsIntoUi() {
        activePreset = ShotTimerService.ShotPreset.fromKey(
            prefs.getString(ShotTimerService.KEY_ACTIVE_PRESET, null)
        )
        for (preset in ShotTimerService.ShotPreset.entries) {
            presetInputs[preset]?.setText(ShotTimerService.readPresetDuration(prefs, preset).toString())
        }
        updatePresetActiveButtons()
    }

    private fun saveAllPresets(selectPreset: ShotTimerService.ShotPreset?) {
        val parsedValues = EnumMap<ShotTimerService.ShotPreset, Long>(ShotTimerService.ShotPreset::class.java)
        for (preset in ShotTimerService.ShotPreset.entries) {
            val raw = presetInputs[preset]?.text?.toString()?.trim()
            val value = raw?.toLongOrNull()?.coerceIn(20L, 5000L)
            if (value == null) {
                Toast.makeText(this, "Enter a valid number (ms) for ${preset.displayName}", Toast.LENGTH_SHORT).show()
                return
            }
            parsedValues[preset] = value
        }

        val editor = prefs.edit()
        for (preset in ShotTimerService.ShotPreset.entries) {
            val value = parsedValues[preset] ?: preset.defaultMs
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
            val bg = presetBtnDrawables[preset] ?: continue
            val isSelected = preset == activePreset
            btn.text = if (isSelected) "ACTIVE" else "Use"
            btn.setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
            bg.setColor(if (isSelected) COLOR_PURPLE else COLOR_SLATE)
            if (isSelected) {
                bg.setStroke(stroke1Px, COLOR_PURPLE_STROKE)
            } else {
                bg.setStroke(0, Color.TRANSPARENT)
            }
        }
    }

    private fun makeButton(label: String, color: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(color)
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

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
