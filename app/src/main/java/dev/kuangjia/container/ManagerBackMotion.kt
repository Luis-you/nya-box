package dev.kuangjia.container

import kotlin.math.abs

/** App swipe geometry; the system owns its outer gesture strips. */
internal object ManagerBackMotion {
    fun edge(x: Float, width: Float, density: Float, leftSystemInset: Int, rightSystemInset: Int): Int {
        if (width <= 0f || x !in 0f..width) return 0
        // Do not start app window conversion in the system strip: that would make the Activity
        // translucent while the platform is choosing its predictive-back animation target.
        if (leftSystemInset > 0 && x < leftSystemInset) return 0
        if (rightSystemInset > 0 && x >= width - rightSystemInset) return 0
        // Keep a reachable app band just inside the system strip, without gesture exclusion rects.
        val left = maxOf(32f * density, leftSystemInset + 24f * density).coerceAtMost(width * .22f)
        val right = maxOf(32f * density, rightSystemInset + 24f * density).coerceAtMost(width * .22f)
        return when { x <= left -> 1; x >= width - right -> -1; else -> 0 }
    }
    fun starts(distance: Float, vertical: Float, slop: Int): Boolean = distance > slop * 2 && distance > abs(vertical) * 1.5f
    fun progress(distance: Float, width: Float): Float = if (width <= 0f) 0f else (distance / width).coerceIn(0f, 1f)
    fun completes(distance: Float, width: Float, density: Float): Boolean = width > 0f && distance >= maxOf(56f * density, width * .25f)
}
