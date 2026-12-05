package dev.kuangjia.container

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.textview.MaterialTextView

/** Shared rows for the settings overview and theme details, with one accessibility target per row. */
internal class PreferenceViews(private val context: Context) {
    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun label(value: String, size: Float = 16f, secondary: Boolean = false) = MaterialTextView(context).apply {
        text = value; textSize = size; setTextColor(context.getColor(if (secondary) R.color.ui_onSurfaceVariant else R.color.ui_onSurface))
    }
    fun heading(value: String) = label(value, 14f).apply {
        setTextColor(context.getColor(R.color.ui_primary)); setPadding(dp(16), dp(28), dp(16), dp(18))
        isAccessibilityHeading = true
    }
    fun shape(card: MaterialCardView, first: Boolean, last: Boolean) {
        val outer = dp(20).toFloat(); val inner = dp(4).toFloat()
        card.shapeAppearanceModel = ShapeAppearanceModel.builder()
            .setTopLeftCornerSize(if (first) outer else inner).setTopRightCornerSize(if (first) outer else inner)
            .setBottomLeftCornerSize(if (last) outer else inner).setBottomRightCornerSize(if (last) outer else inner).build()
    }
    fun card(first: Boolean = false, last: Boolean = false) = MaterialCardView(context).apply {
        cardElevation = 0f; strokeWidth = 0; setCardBackgroundColor(context.getColor(R.color.ui_card))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) }
        shape(this, first, last)
    }
    data class Row(val content: LinearLayout, val summary: TextView, val value: TextView, val toggle: MaterialSwitch?)
    fun row(title: String, description: String, icon: Int, value: String? = null,
            checked: Boolean? = null, enabled: Boolean = true, action: (() -> Unit)? = null,
            changed: ((Boolean) -> Unit)? = null): Row {
        val compact = ManagerPreferences.read(context).compact
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (compact) 64 else 80)
            setPadding(dp(18), dp(if (compact) 12 else 18), dp(16), dp(if (compact) 12 else 18))
            isEnabled = enabled; alpha = if (enabled) 1f else .5f
        }
        container.addView(ImageView(context).apply {
            setImageResource(icon); imageTintList = ColorStateList.valueOf(context.getColor(R.color.ui_onSurfaceVariant))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
        val lines = column()
        lines.addView(label(title, 18f))
        val summary = label(description, 14f, true).apply { visibility = if (description.isBlank()) View.GONE else View.VISIBLE }
        lines.addView(summary, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        container.addView(lines, LinearLayout.LayoutParams(0, -2, 1f))
        val valueView = label(value.orEmpty(), 13f).apply {
            setTextColor(context.getColor(R.color.ui_primary)); gravity = Gravity.END
            maxWidth = dp(124)
        }
        var toggle: MaterialSwitch? = null
        if (checked != null) {
            toggle = MaterialSwitch(context).apply {
                isChecked = checked; isEnabled = enabled; minimumHeight = dp(48)
                contentDescription = title; setOnCheckedChangeListener { _, state -> changed?.invoke(state) }
            }
            container.addView(toggle, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
            container.isFocusable = false
            if (enabled) container.setOnClickListener { toggle.toggle() }
        } else {
            if (value != null) container.addView(valueView, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(14) })
            else if (action != null) container.addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_chevron_right); imageTintList = ColorStateList.valueOf(context.getColor(R.color.ui_onSurfaceVariant))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(12) })
            if (action != null) {
                container.isClickable = enabled; container.isFocusable = enabled
                container.contentDescription = listOfNotNull(title, description, value).joinToString("，")
                lines.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                valueView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                if (enabled) container.setOnClickListener { action() }
            }
        }
        return Row(container, summary, valueView, toggle)
    }
}
