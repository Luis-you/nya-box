package dev.kuangjia.container

import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.Slider

/** Every setting is persisted and consumed by ManagerActivity / ManagerAppearance. */
class ThemeSettingsActivity : ManagerActivity() {
    private lateinit var scalePreview: ManagerScalePreview
    private var committingScale = false
    private val commitScale = Runnable {
        if (!isFinishing && !isDestroyed && !scalePreview.isTouching && !committingScale &&
            ManagerPreferences.read(this).scale != appearance.scale) {
            committingScale = true
            recreate()
        }
    }
    private var dialog: androidx.appcompat.app.AlertDialog? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ui = PreferenceViews(this)
        val root = ManagerScalePreview(this).also { scalePreview = it }.apply { setBackgroundColor(getColor(R.color.ui_surface)) }
        val scroll = NestedScrollView(this).apply { id = R.id.theme_scroll; isFillViewport = true; clipToPadding = false }
        val body = ui.column().apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(28)) }
        body.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_back); setBackgroundResource(R.drawable.about_back_background)
            imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.ui_onSurfaceVariant))
            contentDescription = "返回上一页"; setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
            setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        }, LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
        body.addView(ui.label("主题设置", 38f).apply {
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL); isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(16); bottomMargin = ui.dp(24) })
        fun row(title: String, summary: String, icon: Int, value: String? = null, checked: Boolean? = null,
                enabled: Boolean = true, first: Boolean = false, action: (() -> Unit)? = null,
                changed: ((Boolean) -> Unit)? = null) {
            body.addView(ui.card(first).apply { addView(ui.row(title, summary, icon, value, checked, enabled, action, changed).content) })
        }
        row("主题", "选择应用的主题模式", R.drawable.ic_moon,
            ManagerPreferences.modeLabel(appearance.mode), first = true, action = {
                choose("主题", listOf("跟随系统", "浅色", "深色"), listOf(-1, 1, 2).indexOf(appearance.mode)) { i ->
                    change { putInt("theme", listOf(-1, 1, 2)[i]) }
                }
            })
        val colorDescription = when {
            Build.VERSION.SDK_INT < 30 -> "自定义配色需要 Android 11 及以上"
            !customColorsAvailable -> "本次系统颜色资源加载失败，正在使用默认配色"
            else -> "默认淡紫蓝，也可选择系统配色或自定义颜色"
        }
        row("强调色", colorDescription, R.drawable.ic_palette,
            ManagerPreferences.accentLabel(appearance.accent), enabled = customColorsAvailable,
            action = { chooseAccent() })
        row("调色板风格", "用于推导 Material 3 调色板的色调算法", R.drawable.ic_sparkles,
            ManagerPreferences.palettes.getValue(appearance.palette), enabled = customColorsAvailable, action = {
                val keys = ManagerPreferences.palettes.keys.toList()
                choose("调色板风格", ManagerPreferences.palettes.values.toList(), keys.indexOf(appearance.palette)) { i -> change { putString("palette", keys[i]) } }
            })
        row("色彩规范", "Material 3 色彩规范版本", R.drawable.ic_color_style,
            if (appearance.spec == 2025) "Expressive (2025)" else "标准 (2021)", enabled = customColorsAvailable, action = {
                choose("色彩规范", listOf("标准 (2021)", "Expressive (2025)"), if (appearance.spec == 2025) 1 else 0) { i ->
                    change { putInt("color-spec", if (i == 1) 2025 else 2021) }
                }
            })
        row("预测性返回手势", if (Build.VERSION.SDK_INT >= 34) "使用系统返回过渡，拖动时预览上一页" else "动画预览需要 Android 14 及以上",
            R.drawable.ic_gesture_back, checked = appearance.predictive && Build.VERSION.SDK_INT >= 34,
            enabled = Build.VERSION.SDK_INT >= 34, changed = { state -> change { putBoolean("predictive-back", state) } })
        row("横移返回手势", "从页面左右边缘向内拖动，松手返回上一页", R.drawable.ic_gesture_back,
            checked = appearance.swipe, changed = { state -> change { putBoolean("swipe-back", state) } })
        val scaleCard = ui.card(last = true)
        val scaleBody = ui.column()
        val scaleRow = ui.row("界面缩放", "调整管理界面的显示比例，每次 1%", R.drawable.ic_scale, getString(R.string.theme_scale_percent, appearance.scale))
        scaleBody.addView(scaleRow.content)
        val slider = Slider(this).apply {
            id = R.id.theme_scale; valueFrom = 80f; valueTo = 120f; stepSize = 1f; value = appearance.scale.toFloat()
            contentDescription = "界面缩放，80%至120%，步长1%"; setLabelFormatter { "${it.toInt()}%" }
            addOnChangeListener { _, value, fromUser ->
                scaleRow.value.text = getString(R.string.theme_scale_percent, value.toInt())
                if (fromUser) {
                    ManagerPreferences.update(this@ThemeSettingsActivity) { putInt("ui-scale", value.toInt()) }
                    root.showScale(value.toInt())
                    if (!root.isTouching) scheduleScaleCommit()
                }
            }
        }
        scaleBody.addView(slider, LinearLayout.LayoutParams(-1, ui.dp(56)).apply { setMargins(ui.dp(18), 0, ui.dp(18), ui.dp(16)) })
        scaleCard.addView(scaleBody); body.addView(scaleCard)
        body.addView(MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "恢复主题默认设置"; isAllCaps = false; minHeight = ui.dp(48)
            setOnClickListener {
                dialog = ManagerDialogBuilder(this@ThemeSettingsActivity).setTitle("恢复主题默认设置？")
                    .setMessage("将恢复跟随系统的明暗模式、内置淡紫蓝配色、Tonal Spot、2025 色彩规范、返回手势和 100% 缩放。")
                    .setNegativeButton("取消", null).setPositiveButton("恢复") { _, _ ->
                        ManagerPreferences.reset(this@ThemeSettingsActivity); recreate()
                    }.show()
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(16) })
        scroll.addView(body)
        root.setContent(scroll, slider)
        root.onTouchFinished = { scheduleScaleCommit() }
        savedInstanceState?.takeIf { it.containsKey("scale-anchor") }?.let { root.restoreAnchor(it.getFloat("scale-anchor")) }
        setBackContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom); WindowInsetsCompat.CONSUMED
        }
        val light = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, root).apply { isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
        ViewCompat.requestApplyInsets(root)
    }
    private fun change(action: android.content.SharedPreferences.Editor.() -> Unit) {
        updateManagerPreferences(action)
    }
    private fun scheduleScaleCommit() {
        scalePreview.removeCallbacks(commitScale)
        if (ManagerPreferences.read(this).scale != appearance.scale) scalePreview.postOnAnimation(commitScale)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        scalePreview.anchorFraction()?.let { outState.putFloat("scale-anchor", it) }
    }
    override fun onPause() {
        scalePreview.removeCallbacks(commitScale)
        super.onPause()
    }
    private fun choose(title: String, items: List<String>, selected: Int, action: (Int) -> Unit) {
        dialog = ManagerDialogBuilder(this).setTitle(title).setSingleChoiceItems(items.toTypedArray(), selected) { d, i ->
            d.dismiss(); action(i)
        }.setNegativeButton("取消", null).show()
    }
    private fun chooseAccent() {
        val colors = mutableListOf("")
        val names = mutableListOf("默认 · 淡紫蓝")
        if (Build.VERSION.SDK_INT >= 31) { colors += ManagerPreferences.SYSTEM_ACCENT; names += "系统配色" }
        colors += listOf("#505F91", "#6750A4", "#006A60", "#00639B", "#9C4146", "#7D5700", "#5B6237")
        names += listOf("淡紫蓝种子色", "紫罗兰", "青绿", "海蓝", "玫瑰", "琥珀", "橄榄", "自定义颜色…")
        choose("强调色", names, colors.indexOfFirst { it.equals(appearance.accent, ignoreCase = true) }) { i ->
            if (i == colors.size) customAccent() else change { putString("accent", colors[i]) }
        }
    }
    private fun customAccent() {
        val ui = PreferenceViews(this)
        val input = EditText(this).apply {
            hint = "#RRGGBB，例如 #6750A4"; isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setText(appearance.accent.takeIf { ManagerPreferences.parseColor(it) != null } ?: "#505F91"); selectAll()
        }
        val body = ui.column().apply { setPadding(ui.dp(24), 0, ui.dp(24), 0); addView(input) }
        dialog = ManagerDialogBuilder(this).setTitle("自定义强调色").setView(body)
            .setNegativeButton("取消", null).setPositiveButton("应用", null).show().also { d ->
                d.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val color = input.text.toString().trim().uppercase()
                    if (ManagerPreferences.parseColor(color) == null) input.error = "请输入 # 加六位十六进制颜色"
                    else { d.dismiss(); change { putString("accent", color) } }
                }
            }
    }
    override fun onDestroy() { scalePreview.removeCallbacks(commitScale); dialog?.dismiss(); super.onDestroy() }
}
