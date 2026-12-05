package dev.kuangjia.container

import kotlin.math.abs

/** Geometry shared by the two gesture inputs; no dependency on an Activity or global state. */
internal object ManagerBackMotion {
    fun edge(x: Float, width: Float, density: Float, leftSystemInset: Int, rightSystemInset: Int): Int {
        if (width <= 0f || x !in 0f..width) return 0
        // Keep a reachable app band just inside the system's own gesture strip. Do not exclude
        // system gestures: the outer strip must still drive predictive-back callbacks.
        val left = maxOf(32f * density, leftSystemInset + 24f * density).coerceAtMost(width * .22f)
        val right = maxOf(32f * density, rightSystemInset + 24f * density).coerceAtMost(width * .22f)
        return when { x <= left -> 1; x >= width - right -> -1; else -> 0 }
    }
    fun starts(distance: Float, vertical: Float, slop: Int): Boolean = distance > slop * 2 && distance > abs(vertical) * 1.5f
    fun progress(distance: Float, width: Float): Float = if (width <= 0f) 0f else (distance / width).coerceIn(0f, 1f)
    fun completes(distance: Float, width: Float, density: Float): Boolean = width > 0f && distance >= maxOf(56f * density, width * .25f)
}
