package dev.kuangjia.container

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import androidx.core.view.OneShotPreDrawListener
import androidx.lifecycle.ViewModel
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/** A single in-memory frame survives the existing Activity recreation; no Activity/View is kept. */
internal class ManagerThemeTransition : ViewModel() {
    internal data class Frame(val bitmap: Bitmap, val width: Int, val height: Int,
                              val centerX: Float, val centerY: Float, val targetMode: Int,
                              val capturedAt: Long = SystemClock.uptimeMillis()) {
        fun matches(width: Int, height: Int) = this.width == width && this.height == height
        val radius: Float get() = hypot(max(centerX, width - centerX), max(centerY, height - centerY))
    }
    private var pending: Frame? = null

    fun capture(content: View, anchor: View?, targetMode: Int) {
        clear()
        if (!ValueAnimator.areAnimatorsEnabled() || !content.isAttachedToWindow || !content.isLaidOut ||
            content.width <= 0 || content.height <= 0 || anchor == null || !anchor.isAttachedToWindow) return
        var bitmap: Bitmap? = null
        try {
            // At most 8 MB in ARGB_8888; the bitmap is scaled back to the original content bounds.
            val captureScale = minOf(1.0, sqrt(2_000_000.0 / (content.width.toDouble() * content.height)))
            val image = Bitmap.createBitmap(max(1, (content.width * captureScale).toInt()),
                max(1, (content.height * captureScale).toInt()), Bitmap.Config.ARGB_8888)
            bitmap = image
            content.draw(Canvas(image).apply { scale(image.width.toFloat() / content.width, image.height.toFloat() / content.height) })
            val origin = IntArray(2); val location = IntArray(2)
            content.getLocationInWindow(origin); anchor.getLocationInWindow(location)
            pending = Frame(image, content.width, content.height,
                (location[0] - origin[0] + anchor.width / 2f).coerceIn(0f, content.width.toFloat()),
                (location[1] - origin[1] + anchor.height / 2f).coerceIn(0f, content.height.toFloat()), targetMode)
        } catch (_: RuntimeException) {
            // Visual capture may fail (for example a hardware bitmap); the theme still changes.
            bitmap?.recycle()
        } catch (_: OutOfMemoryError) {
            bitmap?.recycle()
        }
    }

    fun take(targetMode: Int): Frame? {
        val frame = pending ?: return null
        pending = null
        if (frame.targetMode != targetMode || SystemClock.uptimeMillis() - frame.capturedAt > 5_000L ||
            !ValueAnimator.areAnimatorsEnabled()) {
            frame.bitmap.recycle(); return null
        }
        return frame
    }

    fun clear() { pending?.bitmap?.recycle(); pending = null }
    override fun onCleared() { clear() }
}

/** Old content covers the first new frame; a growing hole reveals the live new theme underneath. */
internal class ManagerThemeReveal @JvmOverloads constructor(context: Context, frame: ManagerThemeTransition.Frame? = null,
                                                           finished: (ManagerThemeReveal) -> Unit = {}) : View(context) {
    private var image: ManagerThemeTransition.Frame? = frame
    private var finished: ((ManagerThemeReveal) -> Unit)? = finished
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val hole = Path()
    private val destination = Rect()
    private var animator: ValueAnimator? = null
    private var preDraw: OneShotPreDrawListener? = null
    internal var progress = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }

    init {
        isClickable = frame != null
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        preDraw = OneShotPreDrawListener.add(this) {
            preDraw = null
            val current = image
            if (current == null || !current.matches(width, height) || !ValueAnimator.areAnimatorsEnabled()) finish()
            else {
                val running = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 420L
                    interpolator = PathInterpolator(.2f, 0f, 0f, 1f)
                    addUpdateListener { progress = it.animatedValue as Float }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) { finish() }
                    })
                }
                animator = running
                running.start()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val current = image ?: return
        if (!current.matches(width, height) || progress >= 1f) return
        val saved = canvas.save()
        if (progress > 0f) {
            hole.reset()
            hole.addCircle(current.centerX, current.centerY, current.radius * progress, Path.Direction.CW)
            canvas.clipOutPath(hole)
        }
        destination.set(0, 0, width, height)
        canvas.drawBitmap(current.bitmap, null, destination, paint)
        canvas.restoreToCount(saved)
    }

    fun finish() {
        if (image == null) return
        // Do not recycle a bitmap already submitted to RenderThread; release references instead.
        image = null
        preDraw?.removeListener(); preDraw = null
        val running = animator; animator = null
        running?.removeAllListeners(); running?.removeAllUpdateListeners(); running?.cancel()
        (parent as? ViewGroup)?.removeView(this)
        val callback = finished; finished = null; callback?.invoke(this)
    }

    override fun onDetachedFromWindow() { finish(); super.onDetachedFromWindow() }
}
