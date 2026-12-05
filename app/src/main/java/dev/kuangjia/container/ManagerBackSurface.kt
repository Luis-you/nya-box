package dev.kuangjia.container

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout

/** A real movable page above the previous Activity, never a stored screenshot of that page. */
internal class ManagerBackSurface(context: Context) : FrameLayout(context) {
    private val scrim = View(context).apply {
        setBackgroundColor(Color.BLACK)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    val page = FrameLayout(context).apply {
        setBackgroundColor(context.getColor(R.color.ui_surface))
        clipToOutline = true
    }
    private var animator: ValueAnimator? = null
    internal var progress = 0f; private set
    internal var direction = 1; private set

    init {
        isClickable = true // Exposed space remains part of this window, not a click-through hole.
        addView(scrim, LayoutParams(-1, -1))
        addView(page, LayoutParams(-1, -1))
        page.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val radius = 32f * resources.displayMetrics.density * (progress * 5f).coerceAtMost(1f)
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        render()
    }
    fun begin(side: Int) {
        cancelAnimation()
        direction = if (side < 0) -1 else 1
        show(0f)
    }
    fun show(value: Float) {
        progress = value.coerceIn(0f, 1f)
        render()
    }
    private fun render() {
        page.translationX = direction * width * progress
        page.elevation = if (progress > 0f) 12f * resources.displayMetrics.density else 0f
        page.invalidateOutline()
        scrim.alpha = .28f * (1f - progress)
    }
    fun settle(complete: Boolean, end: () -> Unit = {}) {
        cancelAnimation()
        val target = if (complete) 1f else 0f
        if (!ValueAnimator.areAnimatorsEnabled() || progress == target) { show(target); end(); return }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = (120 + 140 * kotlin.math.abs(target - progress)).toLong()
            interpolator = DecelerateInterpolator()
            addUpdateListener { show(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) { animator = null; end() }
                }
            })
            start()
        }
    }
    fun reset() { cancelAnimation(); show(0f) }
    private fun cancelAnimation() { val previous = animator; animator = null; previous?.cancel() }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); render() }
    override fun onDetachedFromWindow() { cancelAnimation(); super.onDetachedFromWindow() }
}
