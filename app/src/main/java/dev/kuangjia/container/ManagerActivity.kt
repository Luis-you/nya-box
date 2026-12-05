package dev.kuangjia.container

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.math.abs

/** Appearance and navigation are attached to manager Activities, never guest components. */
abstract class ManagerActivity : AppCompatActivity() {
    private lateinit var applied: ManagerAppearance.Applied
    internal val appearance get() = applied.values
    internal val customColorsAvailable get() = applied.colorsApplied
    private var back: OnBackPressedCallback? = null
    private var predictiveRunning = false
    private var startX = 0f
    private var startY = 0f
    private var edge = 0
    private var dragging = false
    private var travelled = 0f
    private var swallowStream = false
    private val touchFilter = ManagerTouchGuard.Filter()
    private val surface: View? get() = findViewById(android.R.id.content)

    override fun attachBaseContext(newBase: Context) {
        applied = ManagerAppearance.wrap(newBase)
        super.attachBaseContext(applied.context)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode = when (appearance.mode) {
            1 -> AppCompatDelegate.MODE_NIGHT_NO
            2 -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        super.onCreate(savedInstanceState)
        back = object : OnBackPressedCallback(false) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                predictiveRunning = appearance.predictive && Build.VERSION.SDK_INT >= 34
                if (predictiveRunning) surface?.animate()?.cancel()
            }
            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (predictiveRunning) preview(backEvent.progress, if (backEvent.swipeEdge == BackEventCompat.EDGE_LEFT) 1 else -1)
            }
            override fun handleOnBackCancelled() { predictiveRunning = false; resetPreview() }
            override fun handleOnBackPressed() { predictiveRunning = false; resetPreview(false); navigateBack() }
        }.also { onBackPressedDispatcher.addCallback(this, it) }
    }
    override fun onResume() {
        super.onResume()
        val values = ManagerPreferences.read(applicationContext)
        if (values != applied.values || ManagerAppearance.seed(applicationContext, values) != applied.seed) {
            recreate(); return
        }
        refreshBackNavigation()
    }
    protected open fun canNavigateBack(): Boolean = !isTaskRoot
    protected open fun navigateBack() { finish() }
    protected fun refreshBackNavigation() { back?.isEnabled = canNavigateBack() }
    protected open fun allowEdgeBack(): Boolean = canNavigateBack()

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (touchFilter.consume(this, event) { super.dispatchTouchEvent(it) }) {
            resetGesture(); return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) swallowStream = false
        if (swallowStream) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) swallowStream = false
            return true
        }
        if (!appearance.swipe || !allowEdgeBack() || predictiveRunning) return super.dispatchTouchEvent(event)
        val width = window.decorView.width.toFloat()
        val density = resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetGesture(); startX = event.x; startY = event.y
                edge = when { event.x <= 20 * density -> 1; event.x >= width - 20 * density -> -1; else -> 0 }
            }
            MotionEvent.ACTION_MOVE -> if (edge != 0) {
                val dx = (event.x - startX) * edge
                val dy = abs(event.y - startY)
                val slop = ViewConfiguration.get(this).scaledTouchSlop
                if (!dragging && (dy > slop && dy > dx || dx < -slop)) edge = 0
                else if (!dragging && dx > slop * 2 && dx > dy * 1.5f) {
                    dragging = true
                    // Cancel the original child stream exactly once before claiming an edge drag.
                    MotionEvent.obtain(event).also { cancel ->
                        try { cancel.action = MotionEvent.ACTION_CANCEL; super.dispatchTouchEvent(cancel) }
                        finally { cancel.recycle() }
                    }
                }
                if (dragging) { travelled = dx.coerceAtLeast(0f); preview((travelled / (width * .4f)).coerceIn(0f, 1f), edge); return true }
            }
            MotionEvent.ACTION_UP -> if (dragging) {
                val complete = travelled >= maxOf(56 * density, width * .22f)
                resetGesture()
                if (complete) onBackPressedDispatcher.onBackPressed()
                return true
            } else edge = 0
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                val consumed = dragging; resetGesture(); if (consumed) { swallowStream = event.actionMasked != MotionEvent.ACTION_CANCEL; return true }
            }
        }
        return super.dispatchTouchEvent(event)
    }
    private fun preview(progress: Float, direction: Int) {
        surface?.apply { scaleX = 1f - .04f * progress; scaleY = scaleX; translationX = direction * width * .06f * progress }
    }
    private fun resetPreview(animate: Boolean = true) {
        surface?.apply {
            animate().cancel()
            if (animate) animate().scaleX(1f).scaleY(1f).translationX(0f).setDuration(140).start()
            else { scaleX = 1f; scaleY = 1f; translationX = 0f }
        }
    }
    private fun resetGesture() { edge = 0; dragging = false; travelled = 0f; resetPreview() }
    override fun onPause() { resetGesture(); predictiveRunning = false; super.onPause() }
}

internal object ManagerTouchGuard {
    private fun blocked(context: Context, event: MotionEvent): Boolean {
        val flags = MotionEvent.FLAG_WINDOW_IS_OBSCURED or
            if (Build.VERSION.SDK_INT >= 29) MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED else 0
        return ManagerPreferences.store(context).getBoolean("block-obscured", true) && event.flags and flags != 0
    }
    class Filter {
        private var rejected = false
        fun consume(context: Context, event: MotionEvent, original: (MotionEvent) -> Boolean): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) rejected = false
            if (blocked(context, event)) {
                if (!rejected && event.actionMasked != MotionEvent.ACTION_DOWN) {
                    MotionEvent.obtain(event).also { cancel ->
                        try { cancel.action = MotionEvent.ACTION_CANCEL; original(cancel) }
                        finally { cancel.recycle() }
                    }
                }
                rejected = true
            }
            val consume = rejected
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) rejected = false
            return consume
        }
    }
    fun install(context: Context, window: Window) {
        val original = window.callback ?: return
        val filter = Filter()
        window.callback = object : Window.Callback by original {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean =
                if (filter.consume(context, event, original::dispatchTouchEvent)) true else original.dispatchTouchEvent(event)
        }
    }
}

/** Preserve the dialog's original callback; no platform or guest input Hook is installed. */
internal class ManagerDialogBuilder(context: Context) : MaterialAlertDialogBuilder(context) {
    override fun create(): AlertDialog = super.create().also { dialog ->
        dialog.setOnShowListener { dialog.window?.let { ManagerTouchGuard.install(context, it) } }
    }
}
