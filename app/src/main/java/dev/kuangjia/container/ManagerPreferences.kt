package dev.kuangjia.container

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color

/** All manager appearance settings keep the existing preference file and night-mode key. */
internal object ManagerPreferences {
    const val SYSTEM_ACCENT = "system"
    data class Values(val mode: Int = -1, val accent: String = "", val palette: String = "tonal",
                      val spec: Int = 2025, val predictive: Boolean = true, val swipe: Boolean = true,
                      val scale: Int = 100, val compact: Boolean = false, val blockObscured: Boolean = true) {
        // Behavior switches do not change Resources or layout and can update the existing Views.
        fun hasSameAppearance(other: Values): Boolean = mode == other.mode && accent == other.accent &&
            palette == other.palette && spec == other.spec && scale == other.scale && compact == other.compact
    }
    val palettes = linkedMapOf("tonal" to "Tonal Spot", "vibrant" to "Vibrant", "expressive" to "Expressive", "neutral" to "Neutral")
    fun store(context: Context): SharedPreferences = context.getSharedPreferences("manager-ui", Context.MODE_PRIVATE)
    fun read(context: Context): Values {
        val p = store(context)
        return Values(p.getInt("theme", -1).takeIf { it in listOf(-1, 1, 2) } ?: -1,
            normalizeAccent(p.getString("accent", "").orEmpty()),
            p.getString("palette", "tonal").takeIf { it in palettes } ?: "tonal",
            p.getInt("color-spec", 2025).takeIf { it == 2021 || it == 2025 } ?: 2025,
            p.getBoolean("predictive-back", true), p.getBoolean("swipe-back", true),
            normalizeScale(p.getInt("ui-scale", 100)), p.getBoolean("compact", false),
            p.getBoolean("block-obscured", true))
    }
    fun modeLabel(mode: Int) = when (mode) { 1 -> "浅色"; 2 -> "深色"; else -> "跟随系统" }
    fun normalizeAccent(value: String) = value.takeIf { it == SYSTEM_ACCENT || parseColor(it) != null }.orEmpty()
    fun accentLabel(value: String) = when (value) { "" -> "默认 · 淡紫蓝"; SYSTEM_ACCENT -> "系统配色"; else -> value.uppercase() }
    fun normalizeScale(value: Int) = value.coerceIn(80, 120)
    fun parseColor(value: String): Int? = if (Regex("#[0-9a-fA-F]{6}").matches(value)) Color.parseColor(value) else null
    fun update(context: Context, action: SharedPreferences.Editor.() -> Unit) = store(context).edit().apply(action).apply()
    fun reset(context: Context) = update(context) {
        putInt("theme", -1); remove("accent"); remove("palette"); remove("color-spec")
        remove("predictive-back"); remove("swipe-back"); remove("ui-scale")
    }
}
