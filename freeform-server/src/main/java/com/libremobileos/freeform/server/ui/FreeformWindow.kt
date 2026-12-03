package com.libremobileos.freeform.server.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Process
import android.provider.Settings
import android.util.Size
import android.util.Slog
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.DisplayInfo
import android.view.GestureDetector
import android.view.Gravity
import android.view.InputDevice
import android.view.MenuInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.PopupMenu
import com.android.server.LocalServices
import com.android.server.ServiceThread
import com.android.server.wm.WindowManagerInternal
import com.libremobileos.freeform.ILMOFreeformDisplayCallback
import com.libremobileos.freeform.server.Debug.dlog
import com.libremobileos.freeform.server.LMOFreeformServiceHolder
import com.libremobileos.freeform.server.SystemServiceHolder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class FreeformWindow(
    val handler: Handler,
    val context: Context,
    private val appConfig: AppConfig,
    val freeformConfig: FreeformConfig
): TextureView.SurfaceTextureListener, ILMOFreeformDisplayCallback.Stub(), View.OnTouchListener,
    WindowManagerInternal.DisplaySecureContentListener {

    var freeformTaskStackListener: FreeformTaskStackListener? = null
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val windowManagerInt = LocalServices.getService(WindowManagerInternal::class.java)
    val windowParams = WindowManager.LayoutParams()
    private val resourceHolder = RemoteResourceHolder(context, FREEFORM_PACKAGE)
    var freeformLayout: ViewGroup? = null
    var freeformWindowView: ViewGroup? = null
    var freeformView: TextureView? = null
    private var topBarView: View? = null
    private var moveHandleIconView: ImageView? = null
    private val moveHandleIcon by lazy { resourceHolder.getDrawable("ic_move_handle") }
    private var bottomBarView: View? = null
    private var actionsMenu: PopupMenu? = null
    var veilView: ViewGroup? = null
    private var displayId = Display.INVALID_DISPLAY
    var defaultDisplayWidth = context.resources.displayMetrics.widthPixels
    var defaultDisplayHeight = context.resources.displayMetrics.heightPixels
    var defaultDisplayRotation = context.display.rotation
    private val hangUpGestureListener = HangUpGestureListener(this)
    private val defaultDisplayInfo = DisplayInfo()
    private val destroyRunnable = Runnable { destroy("destroyRunnable", true) }
    // Keep blocking task and display operations off the window thread.
    private val workerThread =
        ServiceThread("FreeformWindow", Process.THREAD_PRIORITY_DISPLAY, false /* allowIo */)
            .apply { start() }
    private val workerHandler = workerThread.threadHandler
    
    private var isDestroyed = false
    private var landscapeImeSizeLimit: Size? = null
    private val updateImeLayoutRunnable = Runnable { updateImeLayout() }

    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val displayListener = object : DisplayManager.DisplayListener {
        private val info = DisplayInfo()

        override fun onDisplayAdded(displayId: Int) {}

        override fun onDisplayRemoved(displayId: Int) {}

        override fun onDisplayChanged(displayId: Int) {
            if (isDestroyed || displayId != Display.DEFAULT_DISPLAY) return
            val display = displayManager.getDisplay(displayId) ?: return
            if (!display.getDisplayInfo(info)) return
            if (info.rotation == defaultDisplayRotation && info.appWidth == defaultDisplayWidth &&
                info.appHeight == defaultDisplayHeight
            ) return

            defaultDisplayWidth = info.appWidth
            defaultDisplayHeight = info.appHeight
            defaultDisplayRotation = info.rotation
            measureSize()
            actionsMenu?.dismiss()
            if (freeformConfig.isHangUp) toHangUp()
            else changeOrientation()
            measureScale()
            resizeFreeformDisplay()
        }
    }

    companion object {
        private const val TAG = "LMOFreeform/FreeformWindow"
        private const val FREEFORM_PACKAGE = "com.libremobileos.freeform"
        private const val SIDEBAR_PACKAGE = "com.libremobileos.sidebar"
        private const val ALL_APPS_ACTIVITY = "com.libremobileos.sidebar.ui.all_app.AllAppActivity"
        private const val FREEFORM_LAYOUT = "view_freeform"
        private const val ACTIONS_MENU = "freeform_window_actions"
        private const val WINDOW_DESTROY_WAIT_MS = 10000L
        // Let a task finish transitioning to the default display before releasing its old display.
        private const val DISPLAY_RELEASE_DELAY_MS = 500L
        private const val CONTROL_MODE_SETTING = "freeform_control_mode"
        private const val CONTROL_MODE_BUTTON = "Button"
        private const val CONTROL_MODE_GESTURE = "Gesture"
        private const val LEGACY_BUTTON_MODE = "0"
        private const val LEGACY_GESTURE_MODE = "1"
    }

    fun initialize() {
        if (!LMOFreeformServiceHolder.ping()) {
            Slog.e(TAG, "FreeformWindow init failed: service not running")
            destroy("init:service not running")
            return
        }
        val added = runCatching {
            populateFreeformConfig()
            addFreeformView()
        }.onFailure { Slog.e(TAG, "FreeformWindow init failed", it) }.getOrDefault(false)
        if (!added) destroy("init:addFreeform failed")
    }

    override fun onDisplayPaused() {
        //NOT USED
    }

    override fun onDisplayResumed() {
        //NOT USED
    }

    override fun onDisplayStopped() {
        //NOT USED
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        dlog(TAG, "onSurfaceTextureAvailable width:$width height:$height")
        if (displayId < 0) {
            LMOFreeformServiceHolder.createDisplay(freeformConfig, appConfig, Surface(surfaceTexture), this)
        }
        surfaceTexture.setDefaultBufferSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
    }

    override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        surfaceTexture.setDefaultBufferSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
    }

    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
        return true
    }

    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
        //NOT USED
    }

    override fun onDisplayAdd(displayId: Int) {
        Slog.i(TAG, "onDisplayAdd displayId=$displayId, $appConfig")
        handler.post {
            if (isDestroyed) return@post
            this.displayId = displayId
            freeformTaskStackListener = FreeformTaskStackListener(displayId, this)
            SystemServiceHolder.activityTaskManager.registerTaskStackListener(freeformTaskStackListener)
            if (appConfig.taskId != -1) {
                dlog(TAG, "moving taskId=${appConfig.taskId} to freeform display")
                freeformTaskStackListener!!.taskId = appConfig.taskId
                runCatching {
                    // TODO: find a new way for this since getTaskDescription was removed in fwb commit a7cae90a991e
                    // if (SystemServiceHolder.activityTaskManager.getTaskDescription(appConfig.taskId) == null) {
                    //     throw Exception("stale task")
                    // }
                    SystemServiceHolder.activityTaskManager.moveRootTaskToDisplay(appConfig.taskId, displayId)
                }
                .onFailure { e ->
                    Slog.e(TAG, "failed to move task ${appConfig.taskId}: $e, fallback to startApp")
                    startApp()
                }
            } else if (appConfig.userId == -100) {
                if (appConfig.pendingIntent == null) destroy("onDisplayAdd:userId=-100, but pendingIntent is null")
                else {
                    LMOFreeformServiceHolder.startPendingIntent(appConfig.pendingIntent, displayId)
                }
            } else {
                startApp()
            }
        }
    }

    private fun startApp() {
        if (displayId == Display.INVALID_DISPLAY) {
            Slog.e(TAG, "cannot startApp: displayId not yet set!")
            return
        }
        if (LMOFreeformServiceHolder.startApp(context, appConfig, displayId).not())
            destroy("startApp failed")
    }

    override fun onDisplayHasSecureWindowOnScreenChanged(displayId: Int, hasSecureWindowOnScreen: Boolean) {
        handler.post {
            if (isDestroyed || displayId != this.displayId) return@post
            val layout = freeformWindowView ?: return@post
            windowParams.flags = if (hasSecureWindowOnScreen) {
                windowParams.flags or WindowManager.LayoutParams.FLAG_SECURE
            } else {
                windowParams.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
            }
            runCatching { windowManager.updateViewLayout(layout, windowParams) }
                .onFailure { Slog.e(TAG, "updateViewLayout failed: $it") }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(view: View, event: MotionEvent): Boolean {
        val newEvent = MotionEvent.obtain(event)
        val size = freeformLayout?.layoutParams
        val scaleX = freeformConfig.scale * (size?.width ?: view.width) / view.width.coerceAtLeast(1)
        val scaleY = freeformConfig.scale * (size?.height ?: view.height) / view.height.coerceAtLeast(1)
        val scaleMatrix = Matrix().apply {
            setScale(scaleX, scaleY)
        }
        newEvent.transform(scaleMatrix)
        newEvent.setSource(InputDevice.SOURCE_TOUCHSCREEN)
        LMOFreeformServiceHolder.touch(newEvent, displayId)
        newEvent.recycle()
        return true
    }

    /**
     * get freeform screen dimen / freeform view dimen
     */
    private fun populateFreeformConfig() {
        if (context.display.getDisplayInfo(defaultDisplayInfo)) {
            defaultDisplayWidth = defaultDisplayInfo.appWidth
            defaultDisplayHeight = defaultDisplayInfo.appHeight
            defaultDisplayRotation = defaultDisplayInfo.rotation
        }
        measureSize()
        measureScale()
        freeformConfig.apply {
            refreshRate = defaultDisplayInfo.refreshRate
            presentationDeadlineNanos = defaultDisplayInfo.presentationDeadlineNanos
            dlog(TAG, "populateFreeformConfig: $this")
        }
    }

    fun measureSize() {
        val isPortrait = defaultDisplayRotation == Surface.ROTATION_0 ||
                defaultDisplayRotation == Surface.ROTATION_180
        freeformConfig.apply {
            height = (defaultDisplayHeight * (if (isPortrait) 0.4 else 0.7)).roundToInt()
            width = if (isPortrait) {
                (defaultDisplayWidth * 0.7).roundToInt()
            } else {
                // Landscape: increase width by 1.6x while preserving aspect ratio base
                val baseWidth = defaultDisplayHeight * defaultDisplayHeight / defaultDisplayWidth
                (baseWidth * 1.6).roundToInt()
            }
            dlog(TAG, "measureSize: isPortrait=$isPortrait width=$width height=$height")
        }
    }

    fun measureScale() {
        freeformConfig.apply {
            val widthScale = min(defaultDisplayWidth, defaultDisplayHeight) * 1.0f / min(width, height)
            val heightScale = max(defaultDisplayWidth, defaultDisplayHeight) * 1.0f / max(width, height)
            scale = min(widthScale, heightScale)
            freeformWidth = (width * scale).roundToInt()
            freeformHeight = (height * scale).roundToInt()
            dlog(TAG, "measureScale: $scale freeformWidth=$freeformWidth freeformHeight=$freeformHeight")
        }
    }

    /**
     * Called in system handler
     */
    @SuppressLint("WrongConstant")
    private fun addFreeformView(): Boolean {
        dlog(TAG, "addFreeformView")
        val layout = resourceHolder.getLayout(FREEFORM_LAYOUT) ?: return false
        val handle = resourceHolder.getLayoutChildViewByTag<View>(layout, "moveHandle") ?: return false
        topBarView = resourceHolder.getLayoutChildViewByTag(layout, "topBarView") ?: return false
        moveHandleIconView = resourceHolder.getLayoutChildViewByTag(layout, "moveHandleIcon") ?: return false
        veilView = resourceHolder.getLayoutChildViewByTag(layout, "veilView") ?: return false
        bottomBarView = resourceHolder.getLayoutChildViewByTag(layout, "bottomBarView") ?: return false
        val leftScaleView = resourceHolder.getLayoutChildViewByTag<View>(layout, "leftScaleView") ?: return false
        val rightScaleView = resourceHolder.getLayoutChildViewByTag<View>(layout, "rightScaleView") ?: return false
        val gesturePillTouchView = resourceHolder.getLayoutChildViewByTag<View>(layout, "gesturePillTouchView") ?: return false
        val gesturePillView = resourceHolder.getLayoutChildViewByTag<View>(layout, "gesturePill") ?: return false
        val arrowBackView = resourceHolder.getLayoutChildViewByTag<View>(layout, "arrowBack") ?: return false
        val veilAppIconView = resourceHolder.getLayoutChildViewByTag<ImageView>(layout, "veilAppIcon") ?: return false

        runCatching { context.packageManager.getApplicationIcon(appConfig.packageName) }
            .onSuccess { veilAppIconView.setImageDrawable(it) }
            .onFailure { Slog.w(TAG, "Failed to load the resize veil icon", it) }
        handle.setOnClickListener { showWindowActions(it) }
        handle.setOnTouchListener(MoveTouchListener(this))
        if (isGestureMode) {
            gesturePillTouchView.setOnClickListener { goBack() }
            gesturePillTouchView.setOnTouchListener(PillGestureController(this, gesturePillView))
        } else {
            gesturePillTouchView.visibility = View.GONE
            arrowBackView.visibility = View.VISIBLE
            arrowBackView.setOnClickListener { goBack() }
        }
        leftScaleView.setOnTouchListener(ScaleTouchListener(this, false))
        rightScaleView.setOnTouchListener(ScaleTouchListener(this))

        val view = FreeformTextureView(context).apply {
            setOnTouchListener(this@FreeformWindow)
            surfaceTextureListener = this@FreeformWindow
        }
        freeformView = view
        layout.addView(
            view, 0, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        freeformLayout = layout
        val windowView = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val size = layout.layoutParams
                val limit = landscapeImeSizeLimit
                if (limit == null || freeformConfig.isHangUp) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    return
                }

                val width = size.width
                val height = size.height
                val scale = min(limit.width.toFloat() / width, limit.height.toFloat() / height)
                if (scale >= 1f) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    return
                }

                size.width = (width * scale).roundToInt().coerceIn(1, limit.width)
                size.height = (height * scale).roundToInt().coerceIn(1, limit.height)
                try {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                } finally {
                    size.width = width
                    size.height = height
                }
            }
        }.apply {
            setOnApplyWindowInsetsListener { _, insets ->
                handler.removeCallbacks(updateImeLayoutRunnable)
                handler.post(updateImeLayoutRunnable)
                insets
            }
            clipChildren = false
            clipToPadding = false
            addView(
                layout,
                FrameLayout.LayoutParams(
                    freeformConfig.width,
                    freeformConfig.height,
                    Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
                )
            )
        }
        freeformWindowView = windowView
        windowParams.apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            privateFlags = privateFlags or
                    WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                    WindowManager.LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
            receiveInsetsIgnoringZOrder = true
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            setFitInsetsTypes(WindowInsets.Type.systemBars())
            format = PixelFormat.RGBA_8888
            windowAnimations = android.R.style.Animation_Dialog
        }
        // Set initial positioning based on sidebar position
        setSidebarAwarePosition()
        
        runCatching {
            windowManager.addView(windowView, windowParams)
            displayManager.registerDisplayListener(displayListener, handler)
            windowManagerInt.registerDisplaySecureContentListener(this)
        }.onFailure {
            Slog.e(TAG, "addView failed: $it")
            return false
        }
        return true
    }

    private fun updateImeLayout() {
        val window = freeformWindowView ?: return
        if (!window.isAttachedToWindow) return

        val systemBars = WindowInsets.Type.systemBars()
        val ime = WindowInsets.Type.ime()
        val imeFitTypes = systemBars or ime or WindowInsets.Type.displayCutout()
        val metrics = windowManager.currentWindowMetrics
        val bounds = metrics.bounds
        val sizeLimit = if (!freeformConfig.isHangUp && bounds.width() > bounds.height()) {
            val insets = metrics.windowInsets
            if (insets.getInsets(ime).bottom > 0) {
                val safeInsets = insets.getInsets(imeFitTypes)
                Size(
                    (bounds.width() - safeInsets.left - safeInsets.right).coerceAtLeast(1),
                    (bounds.height() - safeInsets.top - safeInsets.bottom).coerceAtLeast(1)
                )
            } else {
                null
            }
        } else {
            null
        }
        if (landscapeImeSizeLimit == sizeLimit) return
        landscapeImeSizeLimit = sizeLimit

        windowParams.apply {
            if (sizeLimit != null) {
                flags = flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS.inv()
                setFitInsetsTypes(imeFitTypes)
            } else {
                flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                setFitInsetsTypes(systemBars)
            }
        }
        windowManager.updateViewLayout(window, windowParams)
        window.requestLayout()
    }

    private fun showWindowActions(anchor: View) {
        if (!anchor.isAttachedToWindow || actionsMenu != null) return

        val resources = anchor.resources
        val menuId = resources.getIdentifier(ACTIONS_MENU, "menu", FREEFORM_PACKAGE)
        if (menuId == 0) {
            Slog.w(TAG, "Missing window actions menu")
            return
        }
        val popupContext = ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault_DayNight)
        val popup = PopupMenu(popupContext, anchor, Gravity.END)
        MenuInflater(anchor.context).inflate(menuId, popup.menu)
        for (index in 0 until popup.menu.size()) {
            val item = popup.menu.getItem(index)
            when (resources.getResourceEntryName(item.itemId)) {
                "freeform_fullscreen" -> item.isVisible = canEnterFullscreen
                "freeform_pin" -> item.isVisible = canPin
            }
        }
        popup.setOnMenuItemClickListener {
            when (resources.getResourceEntryName(it.itemId)) {
                "freeform_pin" -> handleHangUp()
                "freeform_fullscreen" -> enterFullscreen()
                "freeform_close" -> close()
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        popup.setOnDismissListener { actionsMenu = null }
        runCatching { popup.show() }
            .onSuccess { actionsMenu = popup }
            .onFailure { Slog.w(TAG, "Failed to show window actions", it) }
    }

    /**
     * Called in system handler
     */
    @SuppressLint("ClickableViewAccessibility")
    fun handleHangUp() {
        if (!canPin) return
        val layout = freeformWindowView ?: return
        val topBar = topBarView ?: return
        val bottomBar = bottomBarView ?: return
        val view = freeformView ?: return
        
        if (freeformConfig.isHangUp) {
            windowParams.apply {
                x = freeformConfig.notInHangUpX
                y = freeformConfig.notInHangUpY
                flags = flags or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            }
            restoreWindowSize()
            windowManager.updateViewLayout(layout, windowParams)
            topBar.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            freeformConfig.isHangUp = false
            view.setOnTouchListener(this)
            makeSureFreeformInScreen()
        } else {
            freeformConfig.notInHangUpX = windowParams.x
            freeformConfig.notInHangUpY = windowParams.y
            toHangUp()
            topBar.visibility = View.GONE
            bottomBar.visibility = View.GONE
            freeformConfig.isHangUp = true
            val gestureDetector = GestureDetector(context, hangUpGestureListener)
            view.setOnTouchListener { _, event ->
                gestureDetector.onTouchEvent(event)
                if (event.action == MotionEvent.ACTION_UP) makeSureFreeformInScreen()
                true
            }
        }
        updateImeLayout()
    }

    /**
     * Called in system handler
     */
    private fun toHangUp() {
        val layout = freeformWindowView ?: return
        
        windowParams.apply {
            x = (defaultDisplayWidth / 2 - freeformConfig.hangUpWidth / 2)
            y = -(defaultDisplayHeight / 2 - freeformConfig.hangUpHeight / 2)
            flags = flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM.inv()
        }
        setWindowSize(freeformConfig.hangUpWidth, freeformConfig.hangUpHeight)
        runCatching { windowManager.updateViewLayout(layout, windowParams) }.onFailure { Slog.e(TAG, "$it") }
    }

    /**
     * Called in uiHandler
     */
    fun makeSureFreeformInScreen() {
        val size = freeformLayout?.layoutParams ?: return
        val maxX = ((defaultDisplayWidth - size.width) / 2).coerceAtLeast(0)
        val maxY = ((defaultDisplayHeight - size.height) / 2).coerceAtLeast(0)
        val x = windowParams.x.coerceIn(-maxX, maxX)
        val y = windowParams.y.coerceIn(-maxY, maxY)
        if (x != windowParams.x) FreeformAnimation.moveInScreenAnimator(windowParams.x, x, 300, true, this)
        if (y != windowParams.y) FreeformAnimation.moveInScreenAnimator(windowParams.y, y, 300, false, this)
    }

    fun setWindowSize(width: Int, height: Int) {
        val layout = freeformLayout ?: return
        layout.layoutParams = layout.layoutParams.apply {
            this.width = width
            this.height = height
        }
    }

    fun resizeFreeformDisplay() {
        val width = freeformConfig.freeformWidth
        val height = freeformConfig.freeformHeight
        val densityDpi = freeformConfig.densityDpi
        freeformView?.surfaceTexture?.setDefaultBufferSize(width, height)
        workerHandler.post {
            LMOFreeformServiceHolder.resizeFreeform(this, width, height, densityDpi)
        }
    }

    fun restoreWindowSize() {
        setWindowSize(freeformConfig.width, freeformConfig.height)
    }

    fun changeOrientation() {
        if (freeformConfig.isHangUp) {
            setWindowSize(freeformConfig.hangUpWidth, freeformConfig.hangUpHeight)
        } else {
            restoreWindowSize()
        }
        updateImeLayout()
        makeSureFreeformInScreen()
    }

    fun getFreeformId(): String {
        return "${appConfig.packageName},${appConfig.activityName},${appConfig.userId}"
    }

    fun goBack() {
        if (displayId == Display.INVALID_DISPLAY) return
        LMOFreeformServiceHolder.back(displayId)
    }

    enum class WindowAction(val icon: String) {
        Close("ic_minimize"),
        Fullscreen("ic_maximize"),
        Pin("ic_pin")
    }

    fun showActionIcon(action: WindowAction?) {
        moveHandleIconView?.setImageDrawable(
            action?.let { resourceHolder.getDrawable(it.icon) } ?: moveHandleIcon
        )
    }

    fun postOnHandler(action: FreeformWindow.() -> Unit) {
        handler.post { if (!isDestroyed) action() }
    }

    private val isSidebarAllApps: Boolean
        get() = appConfig.packageName == SIDEBAR_PACKAGE &&
                appConfig.activityName == ALL_APPS_ACTIVITY

    val canEnterFullscreen: Boolean
        get() = !isSidebarAllApps

    val canPin: Boolean
        get() = !isSidebarAllApps

    fun enterFullscreen() {
        if (!canEnterFullscreen) return
        val taskId = freeformTaskStackListener?.taskId ?: return
        if (taskId == -1) {
            Slog.e(TAG, "taskId is -1, cannot move")
            return
        }
        workerHandler.post {
            runCatching {
                SystemServiceHolder.activityTaskManager.moveRootTaskToDisplay(taskId, Display.DEFAULT_DISPLAY)
            }.onFailure { Slog.e(TAG, "enterFullscreen failed", it) }
        }
    }

    fun close() {
        dlog(TAG, "close()")
        val taskId = freeformTaskStackListener?.taskId ?: -1
        workerHandler.post {
            runCatching {
                if (taskId != -1) SystemServiceHolder.activityTaskManager.removeTask(taskId)
            }.onSuccess {
                postOnHandler {
                    handler.removeCallbacks(destroyRunnable)
                    handler.postDelayed(destroyRunnable, WINDOW_DESTROY_WAIT_MS)
                }
            }.onFailure { exception ->
                Slog.e(TAG, "removeTask failed: ", exception)
                postOnHandler { destroy("window.close() fallback") }
            }
        }
    }

    private fun removeView() {
        actionsMenu?.dismiss()
        val layout = freeformWindowView ?: return
        if (layout.parent != null) {
            runCatching { windowManager.removeViewImmediate(layout) }
                .onFailure { Slog.e(TAG, "removeView failed", it) }
        }
    }

    @JvmOverloads
    fun destroy(
        callReason: String,
        shouldRemoveTask: Boolean = false,
        delayDisplayRelease: Boolean = false,
    ) {
        Slog.i(TAG, "destroy ${getFreeformId()}, displayId=$displayId callReason: $callReason")
        
        if (isDestroyed) return
        isDestroyed = true

        handler.removeCallbacks(destroyRunnable)
        handler.removeCallbacks(updateImeLayoutRunnable)
        
        freeformTaskStackListener?.let {
            SystemServiceHolder.activityTaskManager.unregisterTaskStackListener(it)
        }
        
        displayManager.unregisterDisplayListener(displayListener)
        
        FreeformWindowManager.removeWindow(this)
        windowManagerInt.unregisterDisplaySecureContentListener(this)

        val taskId = freeformTaskStackListener?.taskId ?: -1
        workerHandler.postDelayed({
            try {
                if (taskId != -1 && shouldRemoveTask) {
                    runCatching { SystemServiceHolder.activityTaskManager.removeTask(taskId) }
                }
                runCatching { LMOFreeformServiceHolder.releaseFreeform(this) }
                    .onFailure { Slog.e(TAG, "releaseFreeform failed", it) }
            } finally {
                handler.post { removeView() }
                workerThread.quitSafely()
            }
        }, if (delayDisplayRelease) DISPLAY_RELEASE_DELAY_MS else 0L)
    }

    private fun setSidebarAwarePosition() {
        val isLandscape = defaultDisplayWidth > defaultDisplayHeight
        val windowWidth = freeformConfig.width
        val margin = 80 // pixels from edge
        
        windowParams.apply {
            if (isLandscape) {
                // Landscape: position on left side of screen
                x = -(defaultDisplayWidth / 2) + (windowWidth / 2) + margin
                y = 0 // center vertically
            } else {
                // Portrait: center on screen
                x = 0 // center horizontally
                y = -(defaultDisplayHeight / 8) // slightly above center
            }
        }
        
        val mode = if (isLandscape) "landscape (left side)" else "portrait (center)"
        dlog(TAG, "Orientation-aware positioning: $mode, windowX=${windowParams.x}, windowY=${windowParams.y}, screenSize=${defaultDisplayWidth}x${defaultDisplayHeight}")
    }
    
    private fun setDefaultPosition() {
        // Use the same left side positioning as default
        setSidebarAwarePosition()
    }

    private val isGestureMode: Boolean
        get() {
            val mode = Settings.System.getString(context.contentResolver, CONTROL_MODE_SETTING)
            return when {
                mode == null -> true
                mode.equals(CONTROL_MODE_BUTTON, ignoreCase = true) ||
                        mode == LEGACY_BUTTON_MODE -> false
                mode.equals(CONTROL_MODE_GESTURE, ignoreCase = true) ||
                        mode == LEGACY_GESTURE_MODE -> true
                else -> true
            }
        }
}
