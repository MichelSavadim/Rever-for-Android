package com.rever.reader

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView

internal class ReaderStyle(private val context: Context) {
    companion object {
        const val chrome = 0xFF151E2B.toInt()
        const val panel = 0xFF1A2533.toInt()
        const val field = 0xFF253347.toInt()
        const val divider = 0xFF35465A.toInt()
        const val text = 0xFFEFF4FA.toInt()
        const val muted = 0xFFB2C2D3.toInt()
        const val accent = 0xFF377DEA.toInt()
        const val accentText = 0xFF8DBAFF.toInt()
        const val paper = 0xFFFFFAEB.toInt()
        const val paperInk = 0xFF574F42.toInt()
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + .5f).toInt()

    fun shape(color: Int, radius: Int = 8, outline: Boolean = false) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (outline) setStroke(dp(1), divider)
    }

    fun ripple(color: Int = Color.TRANSPARENT, radius: Int = 8, outline: Boolean = false) =
        RippleDrawable(ColorStateList.valueOf(0x337FAAFF), shape(color, radius, outline),
            shape(Color.WHITE, radius))

    fun label(value: String = "", size: Float = 14f, color: Int = text, bold: Boolean = false) =
        TextView(context).apply {
            this.text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    fun icon(resource: Int, description: String, click: () -> Unit) = ImageButton(context).apply {
        setImageResource(resource)
        contentDescription = description
        setPadding(dp(10), dp(10), dp(10), dp(10))
        setColorFilter(text)
        background = ripple()
        setOnClickListener { click() }
    }

    fun action(value: String, icon: Int, click: () -> Unit) = Button(context).apply {
        text = value
        textSize = 13f
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setTextColor(textColor())
        setPadding(dp(12), 0, dp(12), 0)
        minimumHeight = 0
        minHeight = 0
        minimumWidth = 0
        minWidth = 0
        compoundDrawablePadding = dp(8)
        if (icon != 0) {
            val drawable = context.getDrawable(icon)?.mutate()
            drawable?.setTint(accentText)
            drawable?.setBounds(0, 0, dp(18), dp(18))
            setCompoundDrawablesRelative(drawable, null, null, null)
        }
        background = ripple(field, outline = true)
        setOnClickListener { click() }
    }

    fun search(hintText: String) = EditText(context).apply {
        isSingleLine = true
        textSize = 14f
        hint = hintText
        setTextColor(textColor())
        setHintTextColor(muted)
        setPadding(dp(10), 0, dp(10), 0)
        val icon = context.getDrawable(R.drawable.ic_reader_search)?.mutate()
        icon?.setTint(muted)
        icon?.setBounds(0, 0, dp(16), dp(16))
        compoundDrawablePadding = dp(7)
        setCompoundDrawablesRelative(icon, null, null, null)
        background = shape(field, outline = true)
    }

    fun progress(description: String) = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1000
        progressTintList = ColorStateList.valueOf(accent)
        progressBackgroundTintList = ColorStateList.valueOf(divider)
        contentDescription = description
    }

    private fun textColor() = text
}
