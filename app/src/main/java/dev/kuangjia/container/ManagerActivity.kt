package dev.kuangjia.container

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.widget.AbsSeekBar
import android.widget.EditText
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.annotation.LayoutRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.app.AlertDialog
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import kotlin.math.abs

/** Appearance and navigation are attached to manager Activities, never guest components. */
abstract class ManagerActivity : AppCompatActivity() {
    private enum class Input { NONE, SYSTEM, TOUCH }
    private lateinit var applied: ManagerAppearance.Applied
    internal val appearance get() = applied.values
    internal val customColorsAvailable get() = applied.colorsApplied
    private var back: OnBackPressedCallback? = null
    private var backSurface: ManagerBackSurface? = null
    private var input = Input.NONE
    private var completing = false
    private var startX = 0f
    private var startY = 0f
    private var edge = 0
    private var dragging = false
    private var travelled = 0f
    private var swallowStream = false
    private val touchFilter = ManagerTouchGuard.Filter()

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
                if (completing) return
                clearPointer()
                input = Input.SYSTEM
                if (appearance.predictive && Build.VERSION.SDK_INT >= 34) {
                    backSurface?.begin(if (backEvent.swipeEdge == BackEventCompat.EDGE_LEFT) 1 else -1)
                }
            }
            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (input == Input.SYSTEM && appearance.predictive && !completing) backSurface?.show(backEvent.progress)
            }
            override fun handleOnBackCancelled() {
                if (input == Input.SYSTEM && !completing) { input = Input.NONE; backSurface?.settle(false) }
            }
            override fun handleOnBackPressed() {
                val animate = input == Input.TOUCH || (input == Input.SYSTEM && appearance.predictive)
                completeBack(animate)
            }
        }.also { onBackPressedDispatcher.addCallback(this, it) }
    }

    /** Only translucent manager subpages install this surface. Main keeps its original pager. */
    protected fun setBackContentView(@LayoutRes layout: Int) {
        installBackSurface { layoutInflater.inflate(layout, it.page, true) }
    }
    protected fun setBackContentView(content: View) {
        installBackSurface { it.page.addView(content, ViewGroup.LayoutParams(-1, -1)) }
    }
    private fun installBackSurface(fill: (ManagerBackSurface) -> Unit) {
        check(backSurface == null) { "Back surface is already installed" }
        val surface = ManagerBackSurface(this)
        fill(surface)
        backSurface = surface
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) { window.isStatusBarContrastEnforced = false; window.isNavigationBarContrastEnforced = false }
        super.setContentView(surface)
        refreshBackNavigation()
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
    protected open fun allowEdgeBack(): Boolean = backSurface != null && canNavigateBack()

    private fun completeBack(animate: Boolean) {
        if (completing) return
        clearPointer()
        val surface = backSurface
        if (animate && surface != null) {
            completing = true
            surface.settle(true) {
                if (!isDestroyed && !isFinishing) {
                    navigateBack()
                    if (isFinishing) suppressSecondExitAnimation()
                    else { completing = false; input = Input.NONE; surface.reset(); refreshBackNavigation() }
                }
            }
        } else {
            input = Input.NONE
            surface?.reset()
            navigateBack()
        }
    }
    @Suppress("DEPRECATION")
    private fun suppressSecondExitAnimation() { overridePendingTransition(0, 0) }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (touchFilter.consume(this, event) { super.dispatchTouchEvent(it) }) {
            if (input != Input.SYSTEM) cancelTouch()
            return true
        }
        if (completing) return true
        // Android sends ACTION_CANCEL when the system takes over an edge gesture. Deliver it to
        // the original child but never use it to erase a predictive preview in progress.
        if (input == Input.SYSTEM) return super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) swallowStream = false
        if (swallowStream) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) swallowStream = false
            return true
        }
        val surface = backSurface
        if (!appearance.swipe || !allowEdgeBack() || surface == null) {
            if (dragging) cancelTouch()
            return super.dispatchTouchEvent(event)
        }
        val density = resources.displayMetrics.density
        val width = surface.width.toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                clearPointer(); input = Input.NONE
                surface.reset()
                startX = event.x; startY = event.y
                val insets = window.decorView.rootWindowInsets?.let {
                    WindowInsetsCompat.toWindowInsetsCompat(it, window.decorView).getInsets(WindowInsetsCompat.Type.systemGestures())
                }
                edge = ManagerBackMotion.edge(event.x, width, density, insets?.left ?: 0, insets?.right ?: 0)
                if (horizontalControlAt(surface.page, event.rawX.toInt(), event.rawY.toInt())) edge = 0
            }
            MotionEvent.ACTION_MOVE -> if (edge != 0) {
                val distance = (event.x - startX) * edge
                val vertical = abs(event.y - startY)
                val slop = ViewConfiguration.get(this).scaledTouchSlop
                if (!dragging && ((vertical > slop && vertical > distance) || distance < -slop)) edge = 0
                else if (!dragging && ManagerBackMotion.starts(distance, vertical, slop)) {
                    dragging = true; input = Input.TOUCH
                    MotionEvent.obtain(event).also { cancel ->
                        try { cancel.action = MotionEvent.ACTION_CANCEL; super.dispatchTouchEvent(cancel) }
                        finally { cancel.recycle() }
                    }
                    surface.begin(edge)
                }
                if (dragging) {
                    travelled = distance.coerceAtLeast(0f)
                    surface.show(ManagerBackMotion.progress(travelled, width))
                    return true
                }
            }
            MotionEvent.ACTION_UP -> if (dragging) {
                travelled = ((event.x - startX) * edge).coerceAtLeast(0f)
                if (ManagerBackMotion.completes(travelled, width, density)) completeBack(true)
                else cancelTouch()
                return true
            } else clearPointer()
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                val consumed = dragging
                cancelTouch()
                if (consumed) { swallowStream = event.actionMasked != MotionEvent.ACTION_CANCEL; return true }
            }
        }
        return super.dispatchTouchEvent(event)
    }
    private fun horizontalControlAt(view: View, x: Int, y: Int): Boolean {
        val bounds = Rect()
        if (!view.getGlobalVisibleRect(bounds) || !bounds.contains(x, y)) return false
        if (view is Slider || view is AbsSeekBar || view is EditText) return true
        if (view is ViewGroup) for (i in view.childCount - 1 downTo 0) if (horizontalControlAt(view.getChildAt(i), x, y)) return true
        return false
    }
    private fun clearPointer() { edge = 0; dragging = false; travelled = 0f }
    private fun cancelTouch() {
        clearPointer(); input = Input.NONE
        backSurface?.settle(false)
    }
    override fun onPause() {
        clearPointer(); input = Input.NONE; swallowStream = false
        if (!isFinishing) { completing = false; backSurface?.reset() }
        super.onPause()
    }
    override fun onDestroy() { backSurface?.reset(); super.onDestroy() }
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
