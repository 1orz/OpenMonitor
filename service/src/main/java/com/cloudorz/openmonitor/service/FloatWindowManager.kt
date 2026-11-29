package com.cloudorz.openmonitor.service

import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import androidx.core.content.edit
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import com.cloudorz.openmonitor.core.common.logging.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.flow.StateFlow

class FloatWindowManager(private val context: Context) {

    companion object {
        private const val TAG = "OM-FloatWindowManager"

        /** 获取真实屏幕尺寸（包含系统栏区域） */
        private fun getRealScreenSize(wm: WindowManager, res: android.content.res.Resources): Point {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                Point(bounds.width(), bounds.height())
            } else {
                val point = Point()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealSize(point)
                if (point.x == 0 || point.y == 0) {
                    point.x = res.displayMetrics.widthPixels
                    point.y = res.displayMetrics.heightPixels
                }
                point
            }
        }

        /** 获取状态栏高度 */
        @android.annotation.SuppressLint("DiscouragedApi", "InternalInsetResource")
        private fun getStatusBarHeight(res: android.content.res.Resources): Int {
            val resId = res.getIdentifier("status_bar_height", "dimen", "android")
            return if (resId > 0) res.getDimensionPixelSize(resId) else 0
        }
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val activeWindows = mutableMapOf<String, FloatWindow>()
    // The in-flight fade-in / fade-out animator per window id. Held so a rapid
    // add→remove→add toggle can cancel the stale animator instead of leaving it
    // ticking updateViewLayout on a detached view.
    private val fadeAnimators = mutableMapOf<String, ValueAnimator>()
    private val posPrefs = context.applicationContext.getSharedPreferences("float_window_pos", Context.MODE_PRIVATE)
    // companionId -> masterId, used to keep pin-style companion overlays stuck to their master
    // through rotation, status-bar show/hide, and immersive-mode transitions.
    private val companionLinks = mutableMapOf<String, String>()

    data class FloatWindow(
        val id: String,
        val view: View,
        val params: WindowManager.LayoutParams,
    )

    fun addWindow(
        id: String,
        width: Int = WindowManager.LayoutParams.WRAP_CONTENT,
        height: Int = WindowManager.LayoutParams.WRAP_CONTENT,
        x: Int = 0,
        y: Int = 100,
        centerHorizontal: Boolean = false,
        centerVertical: Boolean = false,
        draggable: Boolean = true,
        aboveStatusBar: Boolean = false,
        /** Anchor a centerHorizontal, non-draggable overlay (the mini monitor)
         *  to the bottom edge instead of the top. [y] is then interpreted as
         *  an upward offset from the bottom; with the default top anchor it's
         *  a downward offset from the top. */
        verticalAnchorBottom: Boolean = false,
        layoutInScreen: Boolean = false,
        linkedTo: String? = null,
        onInteraction: ((Boolean) -> Unit)? = null,
        onClick: (() -> Unit)? = null,
        onLongClick: (() -> Unit)? = null,
        onDoubleTap: (() -> Unit)? = null,
        darkTheme: StateFlow<Boolean>? = null,
        /** Target alpha after fade-in; lets the caller honour the user's
         *  persisted transparency setting without an update-race on add. */
        alpha: Float = 1.0f,
        content: @Composable () -> Unit,
    ) {
        if (activeWindows.containsKey(id)) {
            // Re-add of a live id: tear the old view down synchronously so we
            // never have two views on screen for the same id mid-fade.
            removeWindow(id, immediate = true)
        }

        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

        val flags = when {
            aboveStatusBar -> baseFlags or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            draggable -> baseFlags or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            onClick != null -> baseFlags or
                if (layoutInScreen) WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN else 0
            else -> baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                if (layoutInScreen) WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN else 0
        }

        val windowType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        val savedX = posPrefs.getInt("${id}_x", Int.MIN_VALUE)
        val savedY = posPrefs.getInt("${id}_y", Int.MIN_VALUE)
        val hasSaved = draggable && savedX != Int.MIN_VALUE && savedY != Int.MIN_VALUE

        val params = WindowManager.LayoutParams(
            width,
            height,
            windowType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = when {
                !hasSaved && centerHorizontal && centerVertical -> Gravity.CENTER
                !hasSaved && centerHorizontal && verticalAnchorBottom ->
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                !hasSaved && centerHorizontal -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
                !hasSaved && centerVertical -> Gravity.CENTER_VERTICAL or Gravity.START
                else -> Gravity.TOP or Gravity.START
            }
            this.x = if (hasSaved) savedX else if (centerHorizontal || centerVertical) 0 else x
            this.y = if (hasSaved) savedY else if (centerVertical) 0 else y
            this.alpha = alpha.coerceIn(0f, 1f)
            // Keep cutout-mode consistent across any window using LAYOUT_IN_SCREEN — otherwise
            // windows in different cutout modes end up in different coordinate spaces, which
            // causes pin companions to drift by a status-bar height on notched / immersive screens.
            if (aboveStatusBar || draggable || layoutInScreen) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        // Companion windows (e.g. pin icon shown when the main monitor is locked) must share the
        // master's layout params exactly, otherwise they sit in a different coordinate space and
        // drift by a status-bar height when rotating or entering immersive mode.
        val master = linkedTo?.let { activeWindows[it] }
        if (master != null) {
            params.flags = master.params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            // Companion must be touchable to receive the unpin click.
            params.gravity = master.params.gravity
            params.layoutInDisplayCutoutMode = master.params.layoutInDisplayCutoutMode
            params.x = master.params.x
            params.y = master.params.y
        }

        val lifecycleOwner = FloatWindowLifecycleOwner()

        val composeView = ComposeView(context).apply {
            setContent {
                if (darkTheme != null) {
                    val isDark by darkTheme.collectAsState()
                    val baseConfig = LocalConfiguration.current
                    val nightConfig = remember(isDark) {
                        Configuration(baseConfig).also { cfg ->
                            cfg.uiMode = (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                                if (isDark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                        }
                    }
                    CompositionLocalProvider(LocalConfiguration provides nightConfig) {
                        content()
                    }
                } else {
                    content()
                }
            }
        }

        // Wrap in DraggableFrameLayout for proper drag + Compose click coexistence
        val rootView: View = when {
            draggable -> {
                DraggableFrameLayout(context, onInteraction, onClick, onLongClick, onDoubleTap, onDragEnd = { px, py ->
                    posPrefs.edit {
                        putInt("${id}_x", px)
                        putInt("${id}_y", py)
                    }
                }).apply {
                    windowParams = params
                    this.windowMgr = this@FloatWindowManager.windowManager
                    addView(composeView, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ))
                }
            }
            onClick != null -> {
                // Touchable but non-draggable (e.g. control panel backdrop)
                FrameLayout(context).apply {
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onClick.invoke()
                    }
                    addView(composeView, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ))
                }
            }
            else -> composeView
        }

        // Set lifecycle on root view so Compose's WindowRecomposer can find it
        rootView.setViewTreeLifecycleOwner(lifecycleOwner)
        rootView.setViewTreeSavedStateRegistryOwner(lifecycleOwner)

        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        // 监听系统栏变化（沉浸模式退出、状态栏出现等），自动修正窗口位置
        if (draggable) {
            rootView.setOnApplyWindowInsetsListener { _, insets ->
                ensureWindowsWithinBounds()
                insets
            }
        } else if (linkedTo != null) {
            // Companion also reacts to inset changes so rotating / toggling fullscreen
            // immediately re-aligns it with its master.
            rootView.setOnApplyWindowInsetsListener { _, insets ->
                alignCompanions()
                insets
            }
        }

        windowManager.addView(rootView, params)
        activeWindows[id] = FloatWindow(id, rootView, params)
        if (linkedTo != null) companionLinks[id] = linkedTo

        // Fade-in on the view, not params.alpha: the window already sits at
        // the caller-requested alpha, and animating params would cost a
        // WindowManager relayout IPC every frame. View alpha runs on the
        // RenderThread.
        run {
            fadeAnimators.remove(id)?.cancel()
            rootView.alpha = 0f
            val fadeIn = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim -> rootView.alpha = anim.animatedValue as Float }
            }
            fadeIn.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (fadeAnimators[id] === fadeIn) fadeAnimators.remove(id)
                }
            })
            fadeAnimators[id] = fadeIn
            fadeIn.start()
        }
    }

    /**
     * Updates the live alpha of an already-added window. No-ops when the
     * id is unknown (e.g. overlay not currently visible). Safe to call
     * while the fade-in is still running — that animates the view's own
     * alpha, which multiplies with this window alpha.
     */
    fun setWindowAlpha(id: String, alpha: Float) {
        val window = activeWindows[id] ?: return
        val clamped = alpha.coerceIn(0f, 1f)
        if (window.params.alpha == clamped) return
        window.params.alpha = clamped
        try {
            windowManager.updateViewLayout(window.view, window.params)
        } catch (e: Exception) {
            Log.d(TAG, "setWindowAlpha($id) failed", e)
        }
    }

    fun removeWindow(id: String, immediate: Boolean = false) {
        // Tear down any companions linked to this master first so we don't leave
        // orphaned pin icons on screen when the master is removed.
        companionLinks.filterValues { it == id }.keys.toList().forEach { compId ->
            removeWindow(compId, immediate = true)
        }
        companionLinks.remove(id)
        // Stop any in-flight fade for this id before starting a new teardown.
        fadeAnimators.remove(id)?.cancel()
        val window = activeWindows.remove(id) ?: return
        if (immediate) {
            try { windowManager.removeView(window.view) } catch (e: Exception) {
                Log.d(TAG, "removeWindow($id) failed", e)
            }
            return
        }
        // Fade-out animation before removing (view alpha, see addWindow).
        // Start from the current alpha so a cancelled fade-in doesn't flash.
        val fadeOut = ValueAnimator.ofFloat(window.view.alpha, 0f).apply {
            duration = 160
            interpolator = AccelerateInterpolator()
            addUpdateListener { anim -> window.view.alpha = anim.animatedValue as Float }
        }
        fadeOut.addListener(object : AnimatorListenerAdapter() {
            // Fires on natural completion AND on cancel — either way the view
            // must come off the window manager.
            override fun onAnimationEnd(animation: android.animation.Animator) {
                try { windowManager.removeView(window.view) } catch (_: Exception) {}
                if (fadeAnimators[id] === fadeOut) fadeAnimators.remove(id)
            }
        })
        fadeAnimators[id] = fadeOut
        fadeOut.start()
    }

    fun removeAllWindows() {
        activeWindows.keys.toList().forEach { removeWindow(it, immediate = true) }
        // Defensively drop any lingering animator references.
        fadeAnimators.values.forEach { it.cancel() }
        fadeAnimators.clear()
    }

    fun isWindowActive(id: String): Boolean = activeWindows.containsKey(id)

    fun getActiveWindowIds(): Set<String> = activeWindows.keys.toSet()

    fun updateWindowPosition(id: String, x: Int, y: Int) {
        val window = activeWindows[id] ?: return
        window.params.x = x
        window.params.y = y
        try {
            windowManager.updateViewLayout(window.view, window.params)
        } catch (e: Exception) {
            Log.d(TAG, "updateWindowPosition($id) failed", e)
        }
    }

    /**
     * Re-anchor a centerHorizontal overlay (the mini monitor) to the top or
     * bottom edge and set its vertical offset, live. Preserves the existing
     * horizontal gravity bits so the window stays centered. [yOffset] is the
     * distance from the anchored edge in px.
     */
    fun updateWindowVerticalAnchor(id: String, anchorBottom: Boolean, yOffset: Int) {
        val window = activeWindows[id] ?: return
        val p = window.params
        val horizontal = p.gravity and Gravity.HORIZONTAL_GRAVITY_MASK
        p.gravity = (if (anchorBottom) Gravity.BOTTOM else Gravity.TOP) or horizontal
        p.y = yOffset.coerceAtLeast(0)
        try {
            windowManager.updateViewLayout(window.view, p)
        } catch (e: Exception) {
            Log.d(TAG, "updateWindowVerticalAnchor($id) failed", e)
        }
    }

    fun updateWindowPositionBounded(id: String, x: Int, y: Int) {
        val window = activeWindows[id] ?: return
        val w = window.view.width.coerceAtLeast(1)
        val h = window.view.height.coerceAtLeast(1)

        val topInset: Int
        val screenW: Int
        val screenH: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            screenW = metrics.bounds.width()
            screenH = metrics.bounds.height()
            topInset = metrics.windowInsets
                .getInsets(android.view.WindowInsets.Type.statusBars()).top
        } else {
            val res = context.resources
            val realSize = getRealScreenSize(windowManager, res)
            screenW = realSize.x
            screenH = realSize.y
            topInset = getStatusBarHeight(res)
        }

        window.params.x = x.coerceIn(0, (screenW - w).coerceAtLeast(0))
        window.params.y = y.coerceIn(topInset, (screenH - h).coerceAtLeast(topInset))

        try {
            windowManager.updateViewLayout(window.view, window.params)
        } catch (e: Exception) {
            Log.d(TAG, "updateWindowPositionBounded($id) failed", e)
        }
    }

    fun getWindowPosition(id: String): Pair<Int, Int>? {
        val window = activeWindows[id] ?: return null
        return window.params.x to window.params.y
    }

    fun saveWindowPosition(id: String) {
        val window = activeWindows[id] ?: return
        posPrefs.edit {
            putInt("${id}_x", window.params.x)
            putInt("${id}_y", window.params.y)
        }
    }

    fun refreshWindowLayout(id: String) {
        val window = activeWindows[id] ?: return
        try {
            window.view.requestLayout()
            windowManager.updateViewLayout(window.view, window.params)
        } catch (e: Exception) {
            Log.d(TAG, "refreshWindowLayout($id) failed", e)
        }
    }

    /**
     * 确保所有可拖拽悬浮窗在当前屏幕安全区域内。
     * 当状态栏出现/消失或屏幕旋转时调用，防止窗口被系统栏遮挡。
     */
    fun ensureWindowsWithinBounds() {
        val topInset: Int
        val screenW: Int
        val screenH: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            screenW = metrics.bounds.width()
            screenH = metrics.bounds.height()
            topInset = metrics.windowInsets
                .getInsets(android.view.WindowInsets.Type.statusBars()).top
        } else {
            val res = context.resources
            val realSize = getRealScreenSize(windowManager, res)
            screenW = realSize.x
            screenH = realSize.y
            topInset = getStatusBarHeight(res)
        }

        activeWindows.values.forEach { window ->
            val v = window.view
            if (v !is DraggableFrameLayout) return@forEach
            val p = window.params
            val w = v.width.coerceAtLeast(1)
            val h = v.height.coerceAtLeast(1)
            val clampedX = p.x.coerceIn(0, (screenW - w).coerceAtLeast(0))
            val clampedY = p.y.coerceIn(topInset, (screenH - h).coerceAtLeast(topInset))
            if (clampedX != p.x || clampedY != p.y) {
                p.x = clampedX
                p.y = clampedY
                try {
                    windowManager.updateViewLayout(v, p)
                } catch (_: Exception) {}
                posPrefs.edit {
                    putInt("${window.id}_x", clampedX)
                    putInt("${window.id}_y", clampedY)
                }
            }
        }
        alignCompanions()
    }

    /**
     * 让所有伴生窗口（如 pin 图标）与它们绑定的主窗口保持完全对齐。
     * 主窗口因旋转、沉浸模式进出、状态栏显隐而被系统重排时调用，避免 pin 漂移。
     */
    fun alignCompanions() {
        if (companionLinks.isEmpty()) return
        companionLinks.forEach { (compId, masterId) ->
            val comp = activeWindows[compId] ?: return@forEach
            val master = activeWindows[masterId] ?: return@forEach
            val cp = comp.params
            val mp = master.params
            val newFlags = mp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            val changed = cp.x != mp.x ||
                cp.y != mp.y ||
                cp.gravity != mp.gravity ||
                cp.layoutInDisplayCutoutMode != mp.layoutInDisplayCutoutMode ||
                cp.flags != newFlags
            if (!changed) return@forEach
            cp.x = mp.x
            cp.y = mp.y
            cp.gravity = mp.gravity
            cp.layoutInDisplayCutoutMode = mp.layoutInDisplayCutoutMode
            cp.flags = newFlags
            try {
                windowManager.updateViewLayout(comp.view, cp)
            } catch (_: Exception) {}
        }
    }

    fun setWindowLocked(id: String, locked: Boolean) {
        val window = activeWindows[id] ?: return
        val rootView = window.view
        if (rootView is DraggableFrameLayout) {
            rootView.isLocked = locked
        }
    }

    /** Set the height (in dp) of the top drag-handle zone. Null means the whole view is draggable. */
    fun setWindowDragHandleHeightDp(id: String, heightDp: Int?) {
        val window = activeWindows[id] ?: return
        val rootView = window.view
        if (rootView is DraggableFrameLayout) {
            rootView.dragHandleHeightPx = heightDp?.let {
                (it * context.resources.displayMetrics.density).toInt()
            }
        }
    }

    fun setWindowTouchable(id: String, touchable: Boolean) {
        val window = activeWindows[id] ?: return
        val p = window.params
        val newFlags = if (touchable) {
            p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (newFlags == p.flags) return
        p.flags = newFlags
        try {
            windowManager.updateViewLayout(window.view, p)
        } catch (e: Exception) {
            Log.d(TAG, "setWindowTouchable($id) failed", e)
        }
    }

    private class DraggableFrameLayout(
        context: Context,
        private val onInteraction: ((Boolean) -> Unit)? = null,
        private val onClick: (() -> Unit)? = null,
        private val onLongClick: (() -> Unit)? = null,
        private val onDoubleTap: (() -> Unit)? = null,
        private val onDragEnd: ((Int, Int) -> Unit)? = null,
    ) : FrameLayout(context) {
        var windowParams: WindowManager.LayoutParams? = null
        var windowMgr: WindowManager? = null
        var isLocked: Boolean = false

        // Height (in px) of the top drag-handle zone. Touches that start below
        // this y-offset (e.g. on the LazyColumn list) are left alone so the
        // child can scroll. When null (unset), the whole view is draggable —
        // used by overlays without an internal scrollable list.
        var dragHandleHeightPx: Int? = null

        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var downInDragHandle = true
        private var isDragging = false
        private var isTouching = false
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

        // Long-press detection
        private val handler = Handler(Looper.getMainLooper())
        private var longPressTriggered = false
        private val longPressRunnable = Runnable {
            if (!isDragging) {
                longPressTriggered = true
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongClick?.invoke()
            }
        }

        // Double-tap detection
        private var lastClickTime = 0L
        private val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong()

        // Deferred single-click firing — only used when an onDoubleTap is
        // also registered, so a quick second tap can pre-empt it and
        // fire the double-tap handler instead of both firing in sequence.
        private val pendingClickRunnable = Runnable {
            if (onClick != null) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick.invoke()
            }
            performClick()
        }

        // Set when a layout request was suppressed mid-gesture; replayed on UP/CANCEL.
        private var pendingLayout = false

        override fun requestLayout() {
            // During drag/touch, suppress child-triggered layout requests
            // to prevent Compose recomposition from calling updateViewLayout
            // which conflicts with drag position updates.
            if (isTouching) {
                pendingLayout = true
                return
            }
            super.requestLayout()
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            val handled = super.dispatchTouchEvent(ev)
            // End-of-gesture reset lives here rather than in onTouchEvent: when a
            // Compose child (button) consumes the gesture, our onTouchEvent never
            // sees the UP, and isTouching would otherwise stay stuck at true.
            val action = ev.actionMasked
            if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && isTouching) {
                handler.removeCallbacks(longPressRunnable)
                isDragging = false
                longPressTriggered = false
                isTouching = false
                onInteraction?.invoke(false)
                // Flush any suppressed layout requests
                if (pendingLayout) {
                    pendingLayout = false
                    super.requestLayout()
                }
            }
            return handled
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = windowParams?.x ?: 0
                    initialY = windowParams?.y ?: 0
                    initialTouchX = ev.rawX
                    initialTouchY = ev.rawY
                    isDragging = false
                    longPressTriggered = false
                    isTouching = true
                    // Only the top drag-handle area (if configured) starts a drag.
                    // Touches on the list area below go straight to children.
                    val handle = dragHandleHeightPx
                    downInDragHandle = handle == null || ev.y <= handle
                    onInteraction?.invoke(true)
                    if (onLongClick != null && downInDragHandle) {
                        handler.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isLocked) return false // Don't intercept drag when locked
                    if (!downInDragHandle) return false // Let list scroll consume it
                    val dx = ev.rawX - initialTouchX
                    val dy = ev.rawY - initialTouchY
                    if (dx * dx + dy * dy > touchSlop * touchSlop) {
                        isDragging = true
                        handler.removeCallbacks(longPressRunnable)
                        return true // Steal the gesture for drag
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                }
            }
            return false
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (!isDragging) {
                        val dx = event.rawX - initialTouchX
                        val dy = event.rawY - initialTouchY
                        if (dx * dx + dy * dy > touchSlop * touchSlop) {
                            isDragging = true
                            handler.removeCallbacks(longPressRunnable)
                        }
                    }
                    val params = windowParams ?: return true
                    val w = width.coerceAtLeast(1)
                    val h = height.coerceAtLeast(1)
                    val newX = initialX + (event.rawX - initialTouchX).toInt()
                    val newY = initialY + (event.rawY - initialTouchY).toInt()

                    // 实时检测状态栏是否存在，有则留出高度，无则撑满
                    val wm = windowMgr
                    val topInset: Int
                    val screenW: Int
                    val screenH: Int
                    if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val metrics = wm.currentWindowMetrics
                        screenW = metrics.bounds.width()
                        screenH = metrics.bounds.height()
                        topInset = metrics.windowInsets
                            .getInsets(android.view.WindowInsets.Type.statusBars()).top
                    } else {
                        val realSize = if (wm != null) getRealScreenSize(wm, resources)
                            else Point(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
                        screenW = realSize.x
                        screenH = realSize.y
                        topInset = getStatusBarHeight(resources)
                    }

                    params.x = newX.coerceIn(0, (screenW - w).coerceAtLeast(0))
                    params.y = newY.coerceIn(topInset, (screenH - h).coerceAtLeast(topInset))
                    try {
                        windowMgr?.updateViewLayout(this, params)
                    } catch (e: Exception) {
                        Log.d(TAG, "DraggableFrameLayout: updateViewLayout failed", e)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (isDragging) {
                        val p = windowParams
                        if (p != null) onDragEnd?.invoke(p.x, p.y)
                    } else if (event.actionMasked == MotionEvent.ACTION_UP && !longPressTriggered) {
                        val now = System.currentTimeMillis()
                        if (onDoubleTap != null && now - lastClickTime < doubleTapTimeout) {
                            // Second tap within window: cancel any deferred
                            // single-click queued from the first tap.
                            handler.removeCallbacks(pendingClickRunnable)
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onDoubleTap.invoke()
                            lastClickTime = 0L
                        } else {
                            lastClickTime = now
                            if (onClick != null && onDoubleTap != null) {
                                // Both handlers present — defer the single-click
                                // so a follow-up tap can pre-empt it.
                                handler.removeCallbacks(pendingClickRunnable)
                                handler.postDelayed(pendingClickRunnable, doubleTapTimeout)
                            } else {
                                if (onClick != null) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                onClick?.invoke()
                                performClick()
                            }
                        }
                    }
                    // isDragging/isTouching reset, onInteraction(false) and the
                    // layout flush happen in dispatchTouchEvent after this returns.
                }
            }
            return true
        }
    }

    private class FloatWindowLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
        private val lifecycleRegistry = LifecycleRegistry(this)
        private val savedStateRegistryController = SavedStateRegistryController.create(this)

        override val lifecycle: Lifecycle
            get() = lifecycleRegistry

        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateRegistryController.savedStateRegistry

        init {
            savedStateRegistryController.performRestore(null)
        }

        fun handleLifecycleEvent(event: Lifecycle.Event) {
            lifecycleRegistry.handleLifecycleEvent(event)
        }
    }
}
