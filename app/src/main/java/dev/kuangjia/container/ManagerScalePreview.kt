package dev.kuangjia.container

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.core.widget.NestedScrollView
import kotlin.math.roundToInt

/** Reflows the existing page during a drag; resource density is committed after the touch stream. */
internal class ManagerScalePreview @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    private val initialDensity = resources.configuration.densityDpi
    private val systemDensity = context.applicationContext.resources.configuration.densityDpi
    private var factor = 1f
    private var pendingAnchor: Float? = null
    private lateinit var scroll: NestedScrollView
    private lateinit var anchor: View
    var isTouching = false; private set
    var onTouchFinished: (() -> Unit)? = null

    fun setContent(content: NestedScrollView, control: View) {
        check(childCount == 0)
        scroll = content
        anchor = control
        scroll.pivotX = 0f
        scroll.pivotY = 0f
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun showScale(percent: Int) {
        val next = (systemDensity * ManagerPreferences.normalizeScale(percent) / 100f).roundToInt() / initialDensity.toFloat()
        if (factor == next) return
        pendingAnchor = anchorFraction()
        factor = next
        requestLayout()
    }

    /** Fraction of the unscaled viewport, so insets and density changes do not move the control. */
    fun anchorFraction(): Float? {
        if (!::anchor.isInitialized || !isLaidOut || !anchor.isLaidOut) return null
        val viewport = height - paddingTop - paddingBottom
        if (viewport <= 0) return null
        return ((anchorContentY() - scroll.scrollY) * scroll.scaleY / viewport).takeIf { it in 0f..1f }
    }

    private fun anchorContentY(): Float = Rect(0, 0, anchor.width, anchor.height).let {
        scroll.offsetDescendantRectToMyCoords(anchor, it)
        it.exactCenterY()
    }

    fun restoreAnchor(fraction: Float) {
        pendingAnchor = fraction.takeIf { it in 0f..1f }
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // This is a single MATCH_PARENT viewport. Its padding stays in physical system-bar pixels.
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(width, height)
        if (!::scroll.isInitialized) return
        val contentWidth = ((width - paddingLeft - paddingRight).coerceAtLeast(0) / factor).roundToInt()
        val contentHeight = ((height - paddingTop - paddingBottom).coerceAtLeast(0) / factor).roundToInt()
        scroll.measure(MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(contentHeight, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (!::scroll.isInitialized) return
        scroll.layout(paddingLeft, paddingTop, paddingLeft + scroll.measuredWidth, paddingTop + scroll.measuredHeight)
        scroll.scaleX = factor
        scroll.scaleY = factor
        pendingAnchor?.let { desired ->
            val target = (height - paddingTop - paddingBottom) * desired / factor
            scroll.scrollTo(scroll.scrollX, (anchorContentY() - target).roundToInt())
        }
        pendingAnchor = null
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) isTouching = true
        try {
            // ViewGroup applies the inverse child matrix, preserving the original Slider target.
            return super.dispatchTouchEvent(event)
        } finally {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                isTouching = false
                onTouchFinished?.invoke()
            }
        }
    }
}
