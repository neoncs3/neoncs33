package com.neoncs3.xtreamiptv

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.Button

/**
 * Consistent, high-contrast action buttons for Android TV / D-pad dialogs.
 * Unfocused actions remain readable; the focused action becomes orange with
 * a dark, thick outline and white text.
 */
internal object XtreamDialogTheme {
    private const val ORANGE = "#F04408"
    private const val ORANGE_FOCUSED = "#C93605"
    private const val DARK_OUTLINE = "#292929"
    private const val SECONDARY_BG = "#E3E3E3"
    private const val SECONDARY_BORDER = "#A6A6A6"
    private const val TEXT = "#353535"
    private const val SOFT_ORANGE = "#FFE7DC"
    private const val DARK_ORANGE_TEXT = "#8A2E0A"
    private const val WHITE = "#FFFFFF"

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun background(
        context: Context,
        fill: String,
        stroke: String,
        strokeWidth: Int
    ) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(context, 11).toFloat()
        setColor(Color.parseColor(fill))
        setStroke(dp(context, strokeWidth), Color.parseColor(stroke))
    }

    private fun style(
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
                // Orange fill + dark 4dp outline makes D-pad selection obvious from a distance.
                background(context, ORANGE_FOCUSED, DARK_OUTLINE, 4)
            } else {
                background(context, normalFill, normalBorder, 2)
            }
            button.setTextColor(
                Color.parseColor(if (focused) WHITE else normalText)
            )
        }

        button.setOnFocusChangeListener { _, focused -> paint(focused) }
        paint(button.hasFocus())
    }

    fun styleButtons(context: Context, dialog: AlertDialog) {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.let {
            style(context, it, ORANGE, "#B83205", WHITE)
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.let {
            style(context, it, SECONDARY_BG, SECONDARY_BORDER, TEXT)
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.let {
            style(context, it, SOFT_ORANGE, ORANGE, DARK_ORANGE_TEXT)
        }
    }

    fun show(context: Context, dialog: AlertDialog) {
        dialog.show()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        styleButtons(context, dialog)
    }
}
