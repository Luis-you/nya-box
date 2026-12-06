package dev.kuangjia.container

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import android.widget.CompoundButton
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.roundToInt

/** One progress value drives the thumb, size and track color; checked state commits immediately. */
internal class AnimatedPreferenceSwitch(context: Context) : CompoundButton(context, null, 0) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val primary = context.getColor(R.color.ui_primary)
    private val onPrimary = context.getColor(R.color.ui_onPrimary)
    private val inactiveTrack = context.getColor(R.color.ui_surfaceContainerHighest)
    private val outline = context.getColor(R.color.ui_outline)
    private var animator: ValueAnimator? = null
    internal var progress = if (isChecked) 1f else 0f; private set
    private var ready = false
    private var downX = 0f
    private var downY = 0f
    private var downProgress = 0f
    private var canDrag = false
    private var dragging = false
    private var swallowStream = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        buttonDrawable = null
        text = ""
        isClickable = true
        isFocusable = true
        setPadding(0, 0, 0, 0)
        val ripple = TypedValue()
        if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)) {
            if (ripple.resourceId != 0) setBackgroundResource(ripple.resourceId)
        }
        ready = true
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Switch"
    override fun performClick(): Boolean = super.performClick()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSizeAndState((64 * density).roundToInt(), widthMeasureSpec, 0),
            resolveSizeAndState((48 * density).roundToInt(), heightMeasureSpec, 0))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = (width - 52 * density) / 2f
        val top = (height - 32 * density) / 2f
        paint.style = Paint.Style.FILL
        paint.color = ColorUtils.blendARGB(inactiveTrack, primary, progress)
        canvas.drawRoundRect(left, top, left + 52 * density, top + 32 * density, 16 * density, 16 * density, paint)
        if (progress < 1f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * density * (1 - progress)
            paint.color = ColorUtils.blendARGB(outline, primary, progress)
            val inset = paint.strokeWidth / 2
            canvas.drawRoundRect(left + inset, top + inset, left + 52 * density - inset,
                top + 32 * density - inset, 16 * density, 16 * density, paint)
        }
        val position = if (layoutDirection == LAYOUT_DIRECTION_RTL) 1 - progress else progress
        paint.style = Paint.Style.FILL
        paint.color = ColorUtils.blendARGB(outline, onPrimary, progress)
        canvas.drawCircle(left + (16 + 20 * position) * density, height / 2f,
            (8 + 4 * progress) * density, paint)
    }

    override fun setChecked(checked: Boolean) {
        val previous = isChecked
        super.setChecked(checked)
        if (ready && previous != isChecked) animateToState()
    }

    private fun animateToState() {
        cancelAnimation()
        val target = if (isChecked) 1f else 0f
        if (!isAttachedToWindow || !isLaidOut || !ValueAnimator.areAnimatorsEnabled() || progress == target) {
            progress = target; invalidate(); return
        }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 240L
            interpolator = PathInterpolator(.2f, 0f, 0f, 1f)
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { if (animator === animation) animator = null }
            })
            start()
        }
    }

    private fun cancelAnimation() { val previous = animator; animator = null; previous?.cancel() }
    private fun cancelClick(event: MotionEvent) {
        MotionEvent.obtain(event).also { cancelled ->
            try { cancelled.action = MotionEvent.ACTION_CANCEL; super.onTouchEvent(cancelled) }
            finally { cancelled.recycle() }
        }
    }
    private fun endDrag() {
        canDrag = false; dragging = false; isPressed = false
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            swallowStream = false; canDrag = true; dragging = false
            downX = event.x; downY = event.y; downProgress = progress
        }
        if (swallowStream) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) swallowStream = false
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (canDrag) {
                val horizontal = abs(event.x - downX)
                val vertical = abs(event.y - downY)
                if (!dragging && vertical > touchSlop && vertical >= horizontal) canDrag = false
                else if (!dragging && horizontal > touchSlop && horizontal > vertical) {
                    cancelAnimation(); cancelClick(event)
                    dragging = true; isPressed = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragging) {
                    val direction = if (layoutDirection == LAYOUT_DIRECTION_RTL) -1 else 1
                    progress = (downProgress + direction * (event.x - downX) / (20 * density)).coerceIn(0f, 1f)
                    invalidate(); return true
                }
            }
            MotionEvent.ACTION_UP -> if (dragging) {
                val target = progress >= .5f
                endDrag()
                if (target != isChecked) performClick()
                else animateToState()
                return true
            } else canDrag = false
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                val consumed = dragging || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN
                endDrag(); animateToState()
                if (consumed) {
                    cancelClick(event); swallowStream = event.actionMasked == MotionEvent.ACTION_POINTER_DOWN
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        cancelAnimation(); endDrag(); swallowStream = false
        progress = if (isChecked) 1f else 0f
        super.onDetachedFromWindow()
    }
}
