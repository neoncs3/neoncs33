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
 * Android TV focus is obvious: orange fill, white 4dp outline, white text.
 */
internal object XtreamDialogTheme {
    private const val BG = "#171717"
    private const val SURFACE = "#242424"
    private const val SURFACE_ALT = "#292929"
    private const val BORDER = "#494949"
    private const val ORANGE = "#F04408"
    private const val ORANGE_FOCUSED = "#C93605"
    private const val WHITE = "#FFFFFF"
    private const val MUTED = "#BDBDBD"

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
                shape(context, ORANGE_FOCUSED, WHITE, 4, 11)
            } else {
                shape(context, normalFill, normalBorder, 2, 11)
            }
            button.setTextColor(Color.parseColor(if (focused) WHITE else normalText))
        }

        button.setOnFocusChangeListener { _, focused -> paint(focused) }
        paint(button.hasFocus())
    }

    fun styleButtons(context: Context, dialog: AlertDialog) {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.let {
            styleButton(context, it, ORANGE, ORANGE, WHITE)
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.let {
            styleButton(context, it, "#333333", BORDER, WHITE)
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.let {
            styleButton(context, it, SURFACE_ALT, ORANGE, WHITE)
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
                            shape(context, ORANGE_FOCUSED, WHITE, 3, 8)
                        } else {
                            shape(context, SURFACE_ALT, BORDER, 1, 8)
                        }
                    }
                }
            }
        }
    }

    fun show(context: Context, dialog: AlertDialog) {
        dialog.show()
        styleDialogSurface(context, dialog)
        styleButtons(context, dialog)
    }
}
