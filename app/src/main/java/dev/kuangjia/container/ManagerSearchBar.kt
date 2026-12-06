package dev.kuangjia.container

import android.content.Context
import android.content.res.ColorStateList
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatEditText
import com.google.android.material.card.MaterialCardView

/** One persistent editor: binding another page must not overwrite that page through its watcher. */
internal class ManagerSearchBar @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
    defStyleAttr: Int = com.google.android.material.R.attr.materialCardViewStyle
) : MaterialCardView(context, attrs, defStyleAttr) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private val tint = ColorStateList.valueOf(context.getColor(R.color.ui_onSurfaceVariant))
    private var binding = false
    var onQueryChanged: (String) -> Unit = {}
    var onSubmit: () -> Unit = {}
    val input = AppCompatEditText(context).apply {
        id = R.id.manager_search_input
        // The owning page saves its query. A shared EditText hierarchy state would cross pages.
        isSaveEnabled = false
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        textSize = 18f
        background = null
        setPadding(0, dp(12), 0, dp(12))
        setTextColor(context.getColor(R.color.ui_onSurface))
        setHintTextColor(tint)
        setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { onSubmit(); true } else false
        }
    }
    private val clear = ImageButton(context).apply {
        id = R.id.manager_search_clear
        setImageResource(R.drawable.ic_close)
        imageTintList = tint
        setBackgroundResource(R.drawable.about_back_background)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        contentDescription = context.getString(R.string.manager_search_clear)
        visibility = View.GONE
        setOnClickListener { input.text?.clear(); input.requestFocus() }
    }

    init {
        id = R.id.manager_search_bar
        radius = dp(28).toFloat()
        cardElevation = 0f
        strokeWidth = 0
        setCardBackgroundColor(context.getColor(R.color.ui_surfaceContainerHigh))
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(18), 0, dp(4), 0)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_search)
                imageTintList = tint
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(clear, LinearLayout.LayoutParams(dp(48), dp(48)))
        }, LayoutParams(-1, -2))
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                if (!binding) onQueryChanged(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    fun bind(query: String, hint: String) {
        input.hint = hint
        if (input.text?.toString() == query) return
        binding = true
        try { input.setText(query); input.setSelection(query.length) } finally { binding = false }
    }
}
