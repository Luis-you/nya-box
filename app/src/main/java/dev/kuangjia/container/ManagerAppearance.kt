package dev.kuangjia.container

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import android.view.ContextThemeWrapper
import dev.kuangjia.container.colorloader.ManagerColorLoader
import dev.kuangjia.container.palette.dynamiccolor.ColorSpec.SpecVersion
import dev.kuangjia.container.palette.dynamiccolor.DynamicScheme
import dev.kuangjia.container.palette.hct.Hct
import dev.kuangjia.container.palette.scheme.*
import kotlin.math.roundToInt

internal object ManagerAppearance {
    private const val DEFAULT_SEED = 0xff505f91.toInt()
    data class Applied(val values: ManagerPreferences.Values, val seed: Int, val colorsApplied: Boolean)
    fun seed(context: Context, values: ManagerPreferences.Values): Int {
        ManagerPreferences.parseColor(values.accent)?.let { return it }
        // During Activity.attach the outer Activity has no base yet. Context.getColor() would
        // initialize its theme through that unfinished Activity; this system color needs no theme.
        return if (values.accent == ManagerPreferences.SYSTEM_ACCENT && Build.VERSION.SDK_INT >= 31)
            context.resources.getColor(android.R.color.system_accent1_500, null)
        else DEFAULT_SEED
    }
    fun scheme(values: ManagerPreferences.Values, seed: Int, dark: Boolean): DynamicScheme {
        val hct = Hct.fromInt(seed)
        val spec = if (values.spec == 2021) SpecVersion.SPEC_2021 else SpecVersion.SPEC_2025
        val phone = DynamicScheme.Platform.PHONE
        return when (values.palette) {
            "vibrant" -> SchemeVibrant(hct, dark, 0.0, spec, phone)
            "expressive" -> SchemeExpressive(hct, dark, 0.0, spec, phone)
            "neutral" -> SchemeNeutral(hct, dark, 0.0, spec, phone)
            else -> SchemeTonalSpot(hct, dark, 0.0, spec, phone)
        }
    }
    fun wrap(base: Context, values: ManagerPreferences.Values): Context {
        val original = base.resources.configuration
        val context = ContextThemeWrapper(base, R.style.Theme_Kuangjia_Manager)
        val factor = values.scale / 100f
        if (values.scale != 100) {
            val config = Configuration().apply { fontScale = 0f }
            config.densityDpi = (original.densityDpi * factor).roundToInt()
            config.screenWidthDp = (original.screenWidthDp / factor).roundToInt()
            config.screenHeightDp = (original.screenHeightDp / factor).roundToInt()
            config.smallestScreenWidthDp = (original.smallestScreenWidthDp / factor).roundToInt()
            context.applyOverrideConfiguration(config)
        }
        // AppCompat owns the night-mode override. Do not touch Resources/theme or install a loader
        // on this intermediate wrapper: AppCompat may replace it (notably when scaling is active).
        return context
    }
    fun install(context: Context, values: ManagerPreferences.Values): Applied {
        val seed = seed(context, values)
        val applied = if (Build.VERSION.SDK_INT >= 30) try {
            val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            ManagerColorLoader.apply(context, colors(context, values, seed, dark)).also { installed ->
                // AppCompat may already have copied a Theme while wrapping. Re-resolve it against
                // the installed table before the Activity clones it or any widgets are inflated.
                if (installed) context.theme.rebase()
            }
        } catch (failure: Exception) { Log.w("NyaTheme", "Manager colors unavailable", failure); false } else false
        return Applied(values, seed, applied)
    }
    /** The uncustomized profile uses the curated light/night resources from the reference design. */
    internal fun colors(context: Context, values: ManagerPreferences.Values, seed: Int, dark: Boolean): Map<Int, Int> {
        val generated = colorMap(scheme(values, seed, dark))
        if (values.accent.isNotEmpty() || values.palette != "tonal" || values.spec != 2025) return generated
        // Read before adding the loader and never request Context.theme during Activity attach.
        return generated.keys.associateWith { context.resources.getColor(it, null) }
    }
    internal fun colorMap(s: DynamicScheme): Map<Int, Int> = linkedMapOf(
        R.color.ui_primary to s.primary, R.color.ui_onPrimary to s.onPrimary,
        R.color.ui_primaryContainer to s.primaryContainer, R.color.ui_onPrimaryContainer to s.onPrimaryContainer,
        R.color.ui_secondary to s.secondary, R.color.ui_onSecondary to s.onSecondary,
        R.color.ui_secondaryContainer to s.secondaryContainer, R.color.ui_onSecondaryContainer to s.onSecondaryContainer,
        R.color.ui_tertiary to s.tertiary, R.color.ui_onTertiary to s.onTertiary,
        R.color.ui_tertiaryContainer to s.tertiaryContainer, R.color.ui_onTertiaryContainer to s.onTertiaryContainer,
        R.color.ui_surface to s.surface, R.color.ui_onSurface to s.onSurface,
        R.color.ui_surfaceVariant to s.surfaceContainerHighest, R.color.ui_onSurfaceVariant to s.onSurfaceVariant,
        R.color.ui_outline to s.outline, R.color.ui_outlineVariant to s.outlineVariant,
        R.color.ui_card to s.surfaceContainerLow, R.color.ui_surfaceContainer to s.surfaceContainer,
        R.color.ui_surfaceContainerHigh to s.surfaceContainerHigh, R.color.ui_surfaceContainerHighest to s.surfaceContainerHighest,
        R.color.ui_surfaceContainerLowest to s.surfaceContainerLowest, R.color.ui_surfaceBright to s.surfaceBright,
        R.color.ui_surfaceDim to s.surfaceDim, R.color.ui_inverseSurface to s.inverseSurface,
        R.color.ui_inverseOnSurface to s.inverseOnSurface, R.color.ui_inversePrimary to s.inversePrimary,
        R.color.ui_error to s.error, R.color.ui_onError to s.onError,
        R.color.ui_errorContainer to s.errorContainer, R.color.ui_onErrorContainer to s.onErrorContainer
    )
}
