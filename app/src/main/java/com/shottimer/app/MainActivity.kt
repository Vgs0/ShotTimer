package com.shottimer.app

import android.app.Activity
import android.content.Intent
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
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var msInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(ShotTimerService.PREFS_NAME, MODE_PRIVATE)
        val savedMs = prefs.getLong(ShotTimerService.KEY_DURATION_MS, 450L)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F1115"))
            setPadding(dp(24), dp(48), dp(24), dp(24))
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
            setPadding(0, dp(8), 0, dp(24))
        }
        root.addView(statusText)

        val accessBtn = makeButton("1. Open Accessibility Settings", "#2563EB") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        root.addView(accessBtn, lpBottom(12))

        val hint = TextView(this).apply {
            text = "Android 13–15 tip: if ShotTimer is greyed out, go to Settings → Apps → ShotTimer → ⋮ → Allow restricted settings."
            textSize = 12f
            setTextColor(Color.parseColor("#9CA3AF"))
            setPadding(0, 0, 0, dp(24))
        }
        root.addView(hint)

        val label = TextView(this).apply {
            text = "Default Timing (ms, 20–5000)"
            textSize = 13f
            setTextColor(Color.parseColor("#D1D5DB"))
            setPadding(0, 0, 0, dp(6))
        }
        root.addView(label)

        val msRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        msInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(savedMs.toString())
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F242D"))
                cornerRadius = dp(10).toFloat()
            }
        }
        msRow.addView(msInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(10)
        })

        val saveBtn = makeButton("Save", "#16A34A") {
            val value = msInput.text.toString().toLongOrNull()?.coerceIn(20L, 5000L)
            if (value == null) {
                Toast.makeText(this, "Enter a valid number in ms", Toast.LENGTH_SHORT).show()
                return@makeButton
            }
            msInput.setText(value.toString())
            prefs.edit().putLong(ShotTimerService.KEY_DURATION_MS, value).apply()
            ShotTimerService.instance?.applyDuration(value)
            Toast.makeText(this, "Saved $value ms", Toast.LENGTH_SHORT).show()
        }
        msRow.addView(saveBtn)
        root.addView(msRow, lpBottom(24))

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

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        val active = ShotTimerService.instance != null
        statusText.text = if (active) "Service: ACTIVE" else "Service: OFF"
        statusText.setTextColor(Color.parseColor(if (active) "#22C55E" else "#EF4444"))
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
