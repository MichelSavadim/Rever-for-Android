package com.rever.reader

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

internal class AppUi(private val activity: Activity, dark: Boolean) {
    val background = if (dark) 0xFF10141E.toInt() else 0xFFF1F5FB.toInt()
    val surface = if (dark) 0xFF192231.toInt() else Color.WHITE
    val raised = if (dark) 0xFF222D3D.toInt() else 0xFFE6EDF8.toInt()
    val outline = if (dark) 0xFF3B485D.toInt() else 0xFFB5C4D9.toInt()
    val ink = if (dark) 0xFFEFF4FC.toInt() else 0xFF19263C.toInt()
    val muted = if (dark) 0xFFAFBBD0.toInt() else 0xFF51627A.toInt()
    val accent = 0xFF3277DD.toInt()
    val accentInk = if (dark) 0xFF94BEFF.toInt() else 0xFF235CAC.toInt()

    val dangerInk = if (dark) 0xFFFF9A9D.toInt() else 0xFFB82939.toInt()
    val dangerFill = if (dark) 0xFF612F3C.toInt() else 0xFFA4253A.toInt()

    fun dp(size: Int) = (size * activity.resources.displayMetrics.density).roundToInt()

    fun shape(color: Int, radius: Int = 12, line: Boolean = false, dashed: Boolean = false) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (dashed) setStroke(dp(1), outline, dp(4).toFloat(), dp(3).toFloat())
            else if (line) setStroke(dp(1), outline)
        }

    fun touch(color: Int = Color.TRANSPARENT, radius: Int = 12, line: Boolean = false, dashed: Boolean = false) =
        RippleDrawable(ColorStateList.valueOf(0x337EB1FF), shape(color, radius, line, dashed),
            shape(Color.WHITE, radius))

    fun label(value: String, size: Float, color: Int = ink, bold: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun drawable(resource: Int, color: Int, size: Int) = activity.getDrawable(resource)?.mutate()?.apply {
        setTint(color)
        setBounds(0, 0, dp(size), dp(size))
    }

    fun icon(resource: Int, description: String, action: () -> Unit) = ImageButton(activity).apply {
        setImageResource(resource)
        setColorFilter(ink)
        contentDescription = description
        background = touch()
        setPadding(dp(11), dp(11), dp(11), dp(11))
        setOnClickListener { action() }
    }

    fun button(value: String, resource: Int = 0, primary: Boolean = false, radius: Int = 10,
               line: Boolean = true, dashed: Boolean = false, action: () -> Unit) = Button(activity).apply {
        text = value
        textSize = 14f
        isAllCaps = false
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(10), 0, dp(10), 0)
        stateListAnimator = null
        setTextColor(if (primary) Color.WHITE else ink)
        background = touch(if (primary) accent else if (dashed) Color.TRANSPARENT else surface,
            radius, line && !primary, dashed)
        if (resource != 0) {
            setCompoundDrawablesRelative(drawable(resource, if (primary) Color.WHITE else muted, 17), null, null, null)
            compoundDrawablePadding = dp(6)
        }
        setOnClickListener { action() }
    }

    fun search() = EditText(activity).apply {
        hint = "Pesquisar livros"
        setSingleLine(true)
        setTextColor(ink)
        setHintTextColor(muted)
        setTextSize(14f)
        setPadding(dp(12), 0, dp(4), 0)
        setCompoundDrawablesRelative(drawable(R.drawable.ic_reader_search, muted, 18), null, null, null)
        compoundDrawablePadding = dp(8)
        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
    }

    fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    fun card() = column().apply {
        background = shape(surface, 13, line = true)
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }

    fun append(parent: LinearLayout, view: View, height: Int = -2, gap: Int = 10) {
        parent.addView(view, LinearLayout.LayoutParams(-1, if (height < 0) height else dp(height)).apply {
            topMargin = dp(gap)
        })
    }

    fun heading(value: String, resource: Int = 0) = label(value, 16f, bold = true).apply {
        if (resource != 0) {
            setCompoundDrawablesRelative(drawable(resource, muted, 20), null, null, null)
            compoundDrawablePadding = dp(9)
        }
    }

    fun panelDialog(): Dialog = Dialog(activity).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }

    fun showPanel(dialog: Dialog, content: View, centered: Boolean = false) {
        dialog.setContentView(content)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(.62f)
            setGravity(if (centered) Gravity.CENTER else Gravity.BOTTOM)
        }
        dialog.show()
        val width = activity.resources.displayMetrics.widthPixels
        dialog.window?.setLayout(if (centered) minOf(width - dp(38), dp(460)) else -1, -2)
    }

    fun line() = View(activity).apply {
        setBackgroundColor(outline)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1))
    }

    fun header(title: String, back: () -> Unit) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(surface)
        setPadding(dp(6), 0, dp(12), 0)
        addView(icon(R.drawable.ic_app_back, "Voltar", back), LinearLayout.LayoutParams(dp(48), dp(56)))
        addView(label(title, 25f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
    }

    fun settingsRow(title: String, details: String, resource: Int, trailing: View? = null,
                    action: () -> Unit) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(13), dp(9), dp(10), dp(9))
        minimumHeight = dp(58)
        background = touch()
        setOnClickListener { action() }
        val leading = ImageView(activity).apply {
            setImageResource(resource)
            setColorFilter(muted)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(leading, LinearLayout.LayoutParams(dp(23), dp(23)).apply { marginEnd = dp(12) })
        addView(column().apply {
            addView(label(title, 16f))
            addView(label(details, 13f, muted))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (trailing != null) addView(trailing)
        else addView(ImageView(activity).apply {
            setImageResource(R.drawable.ic_app_chevron)
            setColorFilter(muted)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(21), dp(21)))
    }

    data class Choice(val title: String, val detail: String, val badge: String? = null)

    fun showChoices(title: String, detail: String, choices: List<Choice>, current: Int,
                    confirm: String = "Confirmar", preview: ((Int) -> Unit)? = null, centered: Boolean = false,
                    onSelected: (Int) -> Unit) {
        if (choices.isEmpty() || activity.isFinishing || activity.isDestroyed) return
        val dialog = panelDialog()
        val sheet = column().apply {
            background = shape(surface, if (centered) 14 else 26, line = centered)
            setPadding(dp(16), dp(20), dp(16), dp(14))
        }
        sheet.addView(label(title, 22f, bold = true))
        if (detail.isNotEmpty()) sheet.addView(label(detail, 14f, muted).apply { setPadding(0, dp(4), 0, dp(12)) })
        val rows = column()
        val scroll = ScrollView(activity).apply { addView(rows) }
        val maxHeight = (activity.resources.displayMetrics.heightPixels * .50f).roundToInt()
        scroll.layoutParams = LinearLayout.LayoutParams(-1, -2)
        sheet.addView(scroll)
        var selected = current.coerceIn(0, choices.lastIndex)
        val radios = mutableListOf<RadioButton>()
        choices.forEachIndexed { index, choice ->
            val row = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(if (centered) 44 else 62)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = if (centered) touch() else touch(backgroundColor(), line = true)
                setOnClickListener {
                    selected = index
                    radios.forEachIndexed { position, radio -> radio.isChecked = position == selected }
                }
            }
            val radio = RadioButton(activity).apply {
                buttonTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(accent, muted))
                isChecked = selected == index
                isClickable = false
                isFocusable = false
            }
            radios.add(radio)
            row.addView(radio, LinearLayout.LayoutParams(dp(45), -2))
            row.addView(column().apply {
                addView(label(choice.title, 15f, bold = true))
                if (choice.detail.isNotEmpty()) addView(label(choice.detail, 12f, muted))
                choice.badge?.let { badge ->
                    addView(label(badge, 11f, accentInk).apply {
                        background = shape(raised, 10)
                        setPadding(dp(7), dp(2), dp(7), dp(2))
                    }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(5) })
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            if (preview != null) row.addView(icon(R.drawable.ic_reader_play, "Ouvir ${choice.title}") {
                preview(index)
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            rows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            if (centered && index < choices.lastIndex) rows.addView(line())
        }
        val footer = LinearLayout(activity).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        if (preview != null) footer.addView(icon(R.drawable.ic_reader_voice, "Ouvir amostra") {
            preview(selected)
        }, LinearLayout.LayoutParams(dp(44), dp(46)))
        if (preview != null) footer.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        footer.addView(button("Cancelar", line = false) { dialog.dismiss() }, LinearLayout.LayoutParams(-2, dp(44)))
        footer.addView(button(confirm, primary = true, radius = 22) {
            dialog.dismiss()
            onSelected(selected)
        }, LinearLayout.LayoutParams(-2, dp(44)).apply { marginStart = dp(4) })
        sheet.addView(footer, LinearLayout.LayoutParams(-1, -2))
        scroll.measure(View.MeasureSpec.makeMeasureSpec(activity.resources.displayMetrics.widthPixels - dp(32),
            View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
        scroll.layoutParams.height = scroll.measuredHeight
        showPanel(dialog, sheet, centered)
    }


    data class Action(val title: String, val primary: Boolean = false, val danger: Boolean = false,
                      val icon: Int = 0, val run: (Dialog) -> Unit = { it.dismiss() })

    fun prompt(title: String, detail: String = "", icon: Int = 0, centered: Boolean = false,
               content: View? = null, actions: List<Action> = listOf(Action("Fechar"))): Dialog {
        val dialog = panelDialog()
        val panel = column().apply {
            background = shape(surface, if (centered) 19 else 24, line = true)
            setPadding(dp(18), dp(if (centered) 18 else 9), dp(18), dp(14))
        }
        if (!centered) panel.addView(View(activity).apply {
            background = shape(outline, 3)
        }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        })
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        if (icon != 0) header.addView(ImageView(activity).apply {
            setImageResource(icon)
            setColorFilter(if (actions.any { it.danger }) dangerInk else accentInk)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = shape(raised, 10, line = true)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })
        header.addView(column().apply {
            addView(label(title, 21f, bold = true))
            if (detail.isNotEmpty()) append(this, label(detail, 14f, muted), gap = 3)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(header)
        if (content != null) {
            if (!centered) append(panel, line(), height = 1, gap = 12)
            val maxHeight = (activity.resources.displayMetrics.heightPixels * if (centered) .44f else .62f).roundToInt()
            val scroll = object : ScrollView(activity) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val limit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxHeight
                        else minOf(maxHeight, MeasureSpec.getSize(heightMeasureSpec))
                    super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
                }
            }
            scroll.addView(content)
            panel.addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f).apply { topMargin = dp(11) })
        }
        if (!centered) append(panel, line(), height = 1, gap = 12)
        val footer = LinearLayout(activity).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        for (item in actions) {
            val view = button(item.title, item.icon, primary = item.primary) { item.run(dialog) }
            if (item.danger) view.background = touch(dangerFill, 10, line = true)
            if (item.danger) view.setTextColor(Color.WHITE)
            footer.addView(view, LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = dp(6)
                view.minimumHeight = dp(42)
            })
        }
        append(panel, HorizontalScrollView(activity).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            addView(footer, android.widget.FrameLayout.LayoutParams(-1, -2))
        }, gap = 12)
        panel.isFocusableInTouchMode = true
        panel.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        showPanel(dialog, panel, centered)
        return dialog
    }

    fun confirm(title: String, message: String, actionTitle: String, icon: Int, danger: Boolean = true, run: () -> Unit) {
        prompt(title, icon = icon, centered = true, content = label(message, 15f, muted),
            actions = listOf(Action("Cancelar"), Action(actionTitle, primary = !danger, danger = danger) {
                it.dismiss()
                run()
            }))
    }

    fun field(hint: String = "", value: String = "", type: Int = InputType.TYPE_CLASS_TEXT,
              multiline: Boolean = false) = EditText(activity).apply {
        inputType = if (multiline) type or InputType.TYPE_TEXT_FLAG_MULTI_LINE else type
        if (!multiline) maxLines = 1
        id = View.generateViewId()
        this.hint = hint
        setText(value)
        setTextColor(ink)
        setHintTextColor(muted)
        textSize = 15f
        gravity = if (multiline) Gravity.TOP else Gravity.CENTER_VERTICAL
        minHeight = dp(if (multiline) 86 else 46)
        setPadding(dp(11), dp(8), dp(11), dp(8))
        background = shape(backgroundColor(), 10, line = true)
    }

    fun labeledField(title: String, input: EditText) = column().apply {
        addView(label(title, 13f, muted, bold = true).apply { labelFor = input.id })
        append(this, input, gap = 5)
    }

    val choiceTint = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(accent, muted))

    fun check(title: String, checked: Boolean = false) = CheckBox(activity).apply {
        text = title
        isChecked = checked
        setTextColor(ink)
        buttonTintList = choiceTint
        minHeight = dp(43)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        background = touch(backgroundColor(), line = true)
    }

    fun option(title: String, resource: Int, detail: String = "", action: () -> Unit) =
        settingsRow(title, detail, resource, action = action).apply {
            minimumHeight = dp(46)
            background = touch(backgroundColor(), line = true)
        }

    fun document(markdown: String) = column().apply {
        fun inline(line: String): CharSequence {
            val formatted = SpannableStringBuilder()
            line.split("**").forEachIndexed { i, text ->
                val start = formatted.length
                formatted.append(text)
                if (i % 2 == 1 && text.isNotEmpty())
                    formatted.setSpan(StyleSpan(Typeface.BOLD), start, formatted.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return formatted
        }
        markdown.trim().split(Regex("\n\\s*\n")).forEach { paragraphs ->
            paragraphs.lines().filter { it.isNotBlank() }.forEachIndexed { index, raw ->
                val line = raw.trim()
                val heading = line.startsWith("#") && line.trimStart('#').startsWith(" ")
                if (line != "# Rever") {
                    val display = if (heading) line.trimStart('#').trimStart() else if (line.startsWith("- "))
                        "• " + line.drop(2) else line
                    append(this, label("", if (heading) 17f else 14f, if (heading) ink else muted, heading).apply {
                        text = inline(display)
                        setLineSpacing(dp(2).toFloat(), 1f)
                    }, gap = if (index == 0) 10 else 3)
                }
            }
        }
    }


    private fun backgroundColor() = background
}
