package dev.zenithblue.freefall.ui

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/**
 * The few building blocks of the app's own screens (docs/08 §8). Plain platform views that
 * take their colours from the device theme, which is Material You on Android 12 and later.
 */
object Ui {
    fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density + 0.5f).toInt()

    /** A scrolling column that becomes the activity's content. */
    fun page(a: Activity): LinearLayout {
        val column = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(a, 20), dp(a, 16), dp(a, 20), dp(a, 32))
        }
        val scroll = ScrollView(a).apply {
            fitsSystemWindows = true
            addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        a.setContentView(scroll)
        return column
    }

    fun headline(parent: LinearLayout, text: String): TextView = text(parent, text, 24f, bold = true, top = 4)

    fun section(parent: LinearLayout, text: String): TextView = text(parent, text, 16f, bold = true, top = 24)

    fun body(parent: LinearLayout, text: String, top: Int = 6): TextView = text(parent, text, 15f, bold = false, top = top)

    fun caption(parent: LinearLayout, text: String, top: Int = 4): TextView =
        text(parent, text, 13f, bold = false, top = top).apply { alpha = 0.72f }

    private fun text(parent: LinearLayout, value: String, sp: Float, bold: Boolean, top: Int): TextView {
        val c = parent.context
        val v = TextView(c).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setLineSpacing(0f, 1.15f)
        }
        parent.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, top) })
        return v
    }

    fun button(parent: LinearLayout, label: String, wide: Boolean = false, top: Int = 10, onClick: () -> Unit): Button {
        val c = parent.context
        val b = Button(c).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick() }
        }
        val w = if (wide) LinearLayout.LayoutParams.MATCH_PARENT else LinearLayout.LayoutParams.WRAP_CONTENT
        parent.addView(b, LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, top) })
        return b
    }

    /** A filled, rounded button for the one thing a screen is for. */
    fun primaryButton(parent: LinearLayout, label: String, color: Int, onColor: Int, top: Int = 16, onClick: () -> Unit): TextView {
        val c = parent.context
        val b = TextView(c).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = android.view.Gravity.CENTER
            setTextColor(onColor)
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                cornerRadius = dp(c, 28).toFloat()
                setColor(color)
            }
            setOnClickListener { onClick() }
        }
        parent.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(c, 56)).apply { topMargin = dp(c, top) })
        return b
    }

    /** A rounded panel on the page. */
    fun card(parent: LinearLayout, top: Int = 14): LinearLayout {
        val c = parent.context
        val night = (c.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 16), dp(c, 12), dp(c, 16), dp(c, 14))
            background = GradientDrawable().apply {
                cornerRadius = dp(c, 16).toFloat()
                setColor(if (night) 0x1FFFFFFF else 0x0F000000)
            }
        }
        parent.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, top) })
        return card
    }

    fun switchRow(parent: LinearLayout, label: String, checked: Boolean, top: Int = 8, onChange: (Boolean) -> Unit): Switch {
        val c = parent.context
        val s = Switch(c).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            isChecked = checked
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }
        parent.addView(s, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, top) })
        return s
    }

    /** One choice out of a few, as radio buttons. [options] maps the stored value to its label. */
    fun choice(parent: LinearLayout, options: List<Pair<String, String>>, current: String, horizontal: Boolean = true, onPick: (String) -> Unit): RadioGroup {
        val c = parent.context
        val group = RadioGroup(c).apply { orientation = if (horizontal) RadioGroup.HORIZONTAL else RadioGroup.VERTICAL }
        for ((value, label) in options) {
            val rb = RadioButton(c).apply {
                id = View.generateViewId()
                text = label
                tag = value
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(0, 0, dp(c, 12), 0)
            }
            group.addView(rb)
            if (value == current) group.check(rb.id)
        }
        group.setOnCheckedChangeListener { g, id ->
            (g.findViewById<RadioButton>(id)?.tag as? String)?.let(onPick)
        }
        parent.addView(group, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, 4) })
        return group
    }

    fun slider(parent: LinearLayout, min: Int, max: Int, current: Int, onChange: (Int) -> Unit, onDone: (Int) -> Unit): SeekBar {
        val c = parent.context
        val sb = SeekBar(c).apply {
            this.max = max - min
            progress = (current - min).coerceIn(0, max - min)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = onChange(progress + min)
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = onDone((seekBar?.progress ?: 0) + min)
            })
        }
        parent.addView(sb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, 6) })
        return sb
    }

    /** setText fires an accessibility event even for the same text; skip it when nothing changed. */
    fun TextView.show(value: CharSequence) {
        if (text.toString() != value.toString()) text = value
    }
}
