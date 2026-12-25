package com.neoncs3.xtreamiptv

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.TextView

/**
 * Shared dark styling for every XStream IPTV settings dialog.
 * Android TV focus is obvious: blue fill, white 3dp outline, white text.
 */
internal object XtreamDialogTheme {
    private const val BG = "#111111"
    private const val SURFACE = "#1C1C20"
    private const val SURFACE_ALT = "#161616"
    private const val BORDER = "#2B2C30"
    private const val ACCENT = "#3D50FA"
    private const val FOCUS_FILL = "#3D50FA"
    private const val WHITE = "#E9EAEE"
    private const val MUTED = "#9BA0A4"

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun shape(
        context: Context,
        fill: String,
        stroke: String = BORDER,
        strokeWidth: Int = 1,
        radius: Int = 16
    ) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(context, radius).toFloat()
        setColor(Color.parseColor(fill))
        setStroke(dp(context, strokeWidth), Color.parseColor(stroke))
    }

    private fun styleButton(
        context: Context,
        button: Button,
        normalFill: String,
        normalBorder: String,
        normalText: String
    ) {
        button.isAllCaps = false
        button.isFocusable = true
        button.isFocusableInTouchMode = true
        button.minHeight = dp(context, 48)
        button.setPadding(dp(context, 18), dp(context, 10), dp(context, 18), dp(context, 10))
        button.textSize = 14f
        button.setTypeface(button.typeface, Typeface.BOLD)

        fun paint(focused: Boolean) {
            button.background = if (focused) {
                shape(context, FOCUS_FILL, WHITE, 3, 11)
            } else {
                shape(context, normalFill, normalBorder, 1, 11)
            }
            // Clear Android theme tint so it cannot cover the custom focus border.
            button.backgroundTintList = null
            button.setTextColor(Color.parseColor(if (focused) WHITE else normalText))
        }

        button.setOnFocusChangeListener { _, focused -> paint(focused) }
        paint(button.hasFocus())
    }

    fun styleButtons(context: Context, dialog: AlertDialog) {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.let {
            styleButton(context, it, ACCENT, ACCENT, WHITE)
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.let {
            styleButton(context, it, "#2B2C30", BORDER, WHITE)
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.let {
            styleButton(context, it, SURFACE_ALT, ACCENT, WHITE)
        }
    }

    private fun styleDialogSurface(context: Context, dialog: AlertDialog) {
        dialog.window?.setBackgroundDrawable(shape(context, BG, BORDER, 1, 18))
        val decor = dialog.window?.decorView
        decor?.findViewById<TextView>(android.R.id.title)?.setTextColor(Color.parseColor(WHITE))
        decor?.findViewById<TextView>(android.R.id.message)?.setTextColor(Color.parseColor(MUTED))

        // Built-in choice lists also use the dark palette; custom rows keep their own focus behavior.
        dialog.listView?.let { list ->
            list.setBackgroundColor(Color.parseColor(SURFACE))
            list.divider = shape(context, BORDER, BORDER, 0, 0)
            list.dividerHeight = dp(context, 1)
            for (index in 0 until list.childCount) {
                val child = list.getChildAt(index)
                if (child is TextView) {
                    child.setTextColor(Color.parseColor(WHITE))
                    child.setPadding(dp(context, 18), dp(context, 13), dp(context, 18), dp(context, 13))
                    child.background = shape(context, SURFACE_ALT, BORDER, 1, 8)
                    child.setOnFocusChangeListener { view, focused ->
                        view.background = if (focused) {
                            shape(context, FOCUS_FILL, WHITE, 3, 8)
                        } else {
                            shape(context, SURFACE_ALT, BORDER, 1, 8)
                        }
                    }
                }
            }
        }
    }

    fun styleVisible(context: Context, dialog: AlertDialog) {
        styleDialogSurface(context, dialog)
        styleButtons(context, dialog)
    }

    fun show(context: Context, dialog: AlertDialog) {
        dialog.show()
        styleVisible(context, dialog)
        // Reapply after the footer has completed attaching to the dialog window.
        dialog.window?.decorView?.post {
            if (dialog.isShowing) styleVisible(context, dialog)
        }
    }
}
