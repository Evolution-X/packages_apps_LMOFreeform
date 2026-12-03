package com.libremobileos.freeform.server.ui

import android.annotation.SuppressLint
import android.app.ActivityTaskManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Process
import android.util.Slog
import android.view.Display
import android.view.DisplayInfo
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.android.server.LocalServices
import com.android.server.ServiceThread
import com.android.server.wm.WindowManagerInternal
import com.libremobileos.freeform.ILMOFreeformDisplayCallback
import com.libremobileos.freeform.server.util.Debug.dlog
import com.libremobileos.freeform.server.LMOFreeformServiceHolder
import com.libremobileos.freeform.server.SystemServiceHolder
import com.libremobileos.freeform.server.util.dpToPx
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class FreeformWindow(
    private val handler: Handler,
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
    lateinit var freeformLayout: ViewGroup
    public lateinit var freeformRootView: ViewGroup
    lateinit var freeformView: TextureView
    private lateinit var topBarView: View
    private lateinit var minimizedIconContainer: View
    private lateinit var minimizedIconImage: ImageView
    lateinit var veilView: ViewGroup
    private var displayId = Display.INVALID_DISPLAY
    var defaultDisplayWidth = context.resources.displayMetrics.widthPixels
    var defaultDisplayHeight = context.resources.displayMetrics.heightPixels
    private val defaultDisplayInfo = DisplayInfo()
    private var displayCreationRequested = false
    private var inputDisplayWidth = 0
    private var inputDisplayHeight = 0
    private var resizeGeneration = 0
    @Volatile private var destroyed = false
    /**
     * For calls into the activity task manager and the display manager: those are synchronous and
     * can block for seconds while the window manager lock is held. Running them on [handler] would
     * stop us from reading this window's input channel, which ANRs the window.
     */
    private val workerThread =
        ServiceThread("FreeformWindow", Process.THREAD_PRIORITY_DISPLAY, false /*allowIo*/)
            .apply { start() }
    private val workerHandler = workerThread.threadHandler

    private var defaultDisplayRotation = context.display.rotation
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}

        override fun onDisplayRemoved(displayId: Int) {}

        override fun onDisplayChanged(changedDisplayId: Int) {
            if (changedDisplayId == displayId) {
                updateInputDisplaySize()
                return
            }
            if (changedDisplayId != Display.DEFAULT_DISPLAY) return
            val info = readDefaultDisplayInfo() ?: return
            if (info.logicalWidth <= 0 || info.logicalHeight <= 0) return
            if (info.rotation == defaultDisplayRotation
                && info.logicalWidth == defaultDisplayWidth
                && info.logicalHeight == defaultDisplayHeight
            ) {
                return
            }
            dlog(
                TAG,
                "onDisplayChanged rotation=${info.rotation} " +
                    "${info.logicalWidth}x${info.logicalHeight}"
            )
            val wasDisplayLandscape = isDisplayLandscape()
            updateDefaultDisplaySize(info)
            val generation = ++rotationGeneration
            val resetPosition = wasDisplayLandscape != isDisplayLandscape()
            FreeformWindowManager.runWhenHostMatchesSize(defaultDisplayWidth, defaultDisplayHeight) {
                if (destroyed || rotationGeneration != generation) return@runWhenHostMatchesSize
                resizeForOrientationChange(rotateContent = false, resetPosition = resetPosition)
                if (freeformConfig.isHangUp) toMinimizedIcon()
            }
        }
    }
    private lateinit var appPackageName: String
    private var appIcon: Drawable? = null
    private var appIsLandscape = false
    private var hasUserResized = false
    private var hangUpAnimationRunning = false
    private var rotationGeneration = 0

    companion object {
        private const val TAG = "LMOFreeform/FreeformWindow"
        private const val FREEFORM_PACKAGE = "com.libremobileos.freeform"
        private const val FREEFORM_LAYOUT = "view_freeform"
        private const val WINDOW_DESTROY_WAIT_MS = 10000L
        // Long enough for the transition that moves the task off this display to finish.
        private const val DISPLAY_RELEASE_DELAY_MS = 500L
        private const val SIDEBAR_PACKAGE = "com.libremobileos.sidebar"
        private const val ALL_APP_ACTIVITY = "com.libremobileos.sidebar.ui.all_app.AllAppActivity"
        private const val MINIMIZED_CONTAINER_WIDTH_DP = 88
        private const val MINIMIZED_CONTAINER_HEIGHT_DP = 72
        private const val MINIMIZED_PEEK_OFFSET_DP = 24
        private const val PORTRAIT_WINDOW_WIDTH_FRACTION = 0.8f
        private const val PORTRAIT_WINDOW_HEIGHT_FRACTION = 0.6f
        private const val LANDSCAPE_PORTRAIT_WINDOW_ASPECT = 0.62f
        private const val LANDSCAPE_APP_ASPECT = 1.6f
        private const val LANDSCAPE_WINDOW_MARGIN_DP = 24
        private const val LANDSCAPE_VERTICAL_MARGIN_DP = 8
        private const val MIN_WINDOW_HEIGHT_DP = 120
        // App icon, four 24dp actions, and their margins in the top bar.
        private const val MIN_WINDOW_WIDTH_DP = 160
    }

    init {
        extractPackageInfo()
        populateFreeformConfig()
        handler.post {
            if (!destroyed && (!LMOFreeformServiceHolder.ping() || !addFreeformView())) {
                destroy("Unable to initialize freeform window")
            }
        }
    }

    override fun onDisplayPaused() {
        //NOT USED
    }

    override fun onDisplayResumed() {
        //NOT USED
    }

    override fun onDisplayStopped() {
        handler.post { destroy("Freeform display stopped") }
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        dlog(TAG, "onSurfaceTextureAvailable width:$width height:$height")
        if (destroyed) return
        surfaceTexture.setDefaultBufferSize(freeformConfig.freeformWidth, freeformConfig.freeformHeight)
        if (displayCreationRequested) return

        displayCreationRequested = true
        val surface = Surface(surfaceTexture)
        // Enqueue creation on the same worker as release so closing during startup is safe.
        workerHandler.post {
            runCatching {
                LMOFreeformServiceHolder.createDisplay(freeformConfig, appConfig, surface, this)
            }.onFailure { error ->
                surface.release()
                Slog.e(TAG, "Could not create freeform display", error)
                destroy("Freeform display creation failed")
            }
        }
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
            if (destroyed || this.displayId != Display.INVALID_DISPLAY) return@post
            this.displayId = displayId
            updateInputDisplaySize()

            val listener = FreeformTaskStackListener(displayId, this)
            freeformTaskStackListener = listener

            val arrowBack = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "arrowBack")
            if (arrowBack == null) {
                destroy("Freeform back control is missing")
                return@post
            }
            arrowBack.setOnClickListener(RightViewClickListener(displayId))

            workerHandler.post launchTask@{
                if (destroyed) return@launchTask
                runCatching {
                    val taskManager = SystemServiceHolder.activityTaskManager
                    taskManager.registerTaskStackListener(listener)
                    if (appConfig.taskId != ActivityTaskManager.INVALID_TASK_ID) {
                        listener.taskId = appConfig.taskId
                        runCatching {
                            taskManager.moveRootTaskToDisplay(appConfig.taskId, displayId)
                        }.onFailure { error ->
                            listener.taskId = ActivityTaskManager.INVALID_TASK_ID
                            Slog.e(TAG, "Could not move task ${appConfig.taskId} to freeform", error)
                            startApp()
                        }
                    } else if (appConfig.userId == -100) {
                        val pendingIntent = appConfig.pendingIntent
                        if (pendingIntent == null) {
                            destroy("Missing pending intent for freeform launch")
                        } else {
                            LMOFreeformServiceHolder.startPendingIntent(pendingIntent, displayId)
                        }
                    } else {
                        startApp()
                    }
                }.onFailure { error ->
                    Slog.e(TAG, "Could not start the freeform task", error)
                    destroy("Freeform task launch failed")
                }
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
        if (displayId != this.displayId) return;
        dlog(TAG, "onDisplayHasSecureWindowOnScreenChanged: $hasSecureWindowOnScreen")
        handler.post {
            windowParams.flags = if (hasSecureWindowOnScreen) {
                windowParams.flags or WindowManager.LayoutParams.FLAG_SECURE
            } else {
                windowParams.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
            }
            runCatching { FreeformWindowManager.updateWindowSecurity(this@FreeformWindow) }
                .onFailure { Slog.e(TAG, "updateViewLayout failed: $it") }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(view: View, event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) bringToFront()
        if (displayId == Display.INVALID_DISPLAY || view.width <= 0 || view.height <= 0
            || inputDisplayWidth <= 0 || inputDisplayHeight <= 0
        ) return true
        val newEvent = MotionEvent.obtain(event)
        runCatching {
            val scaleMatrix = Matrix().apply {
                setScale(
                    inputDisplayWidth.toFloat() / view.width,
                    inputDisplayHeight.toFloat() / view.height,
                )
            }
            newEvent.transform(scaleMatrix)
            newEvent.setSource(InputDevice.SOURCE_TOUCHSCREEN)
            LMOFreeformServiceHolder.touch(newEvent, displayId)
        }.onFailure { error ->
            Slog.w(TAG, "Could not forward touch to display $displayId", error)
        }
        newEvent.recycle()
        return true
    }

    /**
     * get freeform screen dimen / freeform view dimen
     */
    private fun populateFreeformConfig() {
        readDefaultDisplayInfo()?.let(::updateDefaultDisplaySize)
        val (width, height) = getDefaultContentSize()
        freeformConfig.width = width
        freeformConfig.height = height
        updateVirtualDisplaySize()
        freeformConfig.refreshRate = defaultDisplayInfo.refreshRate
        freeformConfig.presentationDeadlineNanos = defaultDisplayInfo.presentationDeadlineNanos
    }

    private fun getDefaultContentSize(): Pair<Int, Int> {
        val safeArea = getSafeArea()
        val caption = captionHeight()
        if (isDisplayLandscape()) {
            val margin = LANDSCAPE_VERTICAL_MARGIN_DP.dpToPx(context).roundToInt()
            val height = (safeArea.height() - 2 * margin - caption).coerceAtLeast(1)
            val width = if (appIsLandscape) {
                (height * LANDSCAPE_APP_ASPECT).roundToInt()
            } else {
                ((height + caption) * LANDSCAPE_PORTRAIT_WINDOW_ASPECT).roundToInt()
            }
            return constrainSize(width, height, safeArea)
        }
        val width = (safeArea.width() * PORTRAIT_WINDOW_WIDTH_FRACTION).roundToInt()
        val height = (safeArea.height() * PORTRAIT_WINDOW_HEIGHT_FRACTION).roundToInt() - caption
        val contentHeight = if (appIsLandscape) {
            min(height, (width / LANDSCAPE_APP_ASPECT).roundToInt())
        } else {
            height
        }
        return constrainSize(width, contentHeight, safeArea)
    }

    fun resizeFreeformTo(
        requestedWidth: Float,
        requestedHeight: Float,
        isRight: Boolean,
        startWidth: Int,
        startHeight: Int,
        startLayoutWidth: Int,
        startLayoutHeight: Int,
        startWindowX: Int,
        startWindowY: Int,
    ) {
        val chromeWidth = (startLayoutWidth - startWidth).coerceAtLeast(0)
        val chromeHeight = (startLayoutHeight - startHeight).coerceAtLeast(0)
        val hostWidth = hostWidth()
        val hostHeight = hostHeight()
        val startLeft = (hostWidth - startLayoutWidth) / 2 + startWindowX
        val startRight = startLeft + startLayoutWidth
        val startTop = (hostHeight - startLayoutHeight) / 2 + startWindowY
        val safeArea = getSafeArea()
        val maxWidth = if (isRight) safeArea.right - startLeft else startRight - safeArea.left
        val maxHeight = safeArea.bottom - startTop
        val (width, height) = constrainSize(
            requestedWidth.roundToInt(), requestedHeight.roundToInt(), safeArea,
            maxWidth - chromeWidth, maxHeight - chromeHeight,
        )
        setContentSize(width, height)
        val outerWidth = width + chromeWidth
        val outerHeight = height + chromeHeight
        val left = if (isRight) startLeft else startRight - outerWidth
        windowParams.x = left - (hostWidth - outerWidth) / 2
        windowParams.y = startTop - (hostHeight - outerHeight) / 2
        updateWindowLayout()
    }

    fun finishResize() {
        val width = freeformRootView.layoutParams.width
        val height = freeformRootView.layoutParams.height
        if (width == freeformConfig.width && height == freeformConfig.height) {
            revealResizedContent()
        } else {
            hasUserResized = true
            applyContentSize(width, height)
        }
        makeSureFreeformInScreen()
    }

    fun beginResize() {
        ++resizeGeneration
        freeformRootView.visibility = View.INVISIBLE
        veilView.visibility = View.VISIBLE
    }

    fun cancelResize(width: Int, height: Int, x: Int, y: Int) {
        ++resizeGeneration
        setContentSize(width, height)
        windowParams.x = x
        windowParams.y = y
        updateWindowLayout()
        revealResizedContent()
    }

    private fun revealResizedContent() {
        if (destroyed || freeformConfig.isHangUp) return
        freeformRootView.visibility = View.VISIBLE
        veilView.visibility = View.GONE
    }

    fun updateWindowLayout() {
        FreeformWindowManager.updateWindowLayout(this)
    }

    fun bringToFront() {
        FreeformWindowManager.bringToFront(this)
    }

    fun onActivityRequestedOrientationChanged(requestedOrientation: Int) {
        handler.post {
            val isLandscape = requestedOrientation.toFixedLandscape() == true
            val orientationChanged = appIsLandscape != isLandscape
            appIsLandscape = isLandscape
            if (orientationChanged) resizeForOrientationChange(rotateContent = true)
        }
    }

    private fun resizeForOrientationChange(
        rotateContent: Boolean,
        resetPosition: Boolean = false,
    ) {
        handler.post {
            if (destroyed) return@post
            val width = freeformConfig.width
            val height = freeformConfig.height
            val swapAxes = rotateContent && ((width > height) != appIsLandscape)
            val (newWidth, newHeight) = if (hasUserResized) {
                constrainSize(
                    if (swapAxes) height else width,
                    if (swapAxes) width else height,
                )
            } else {
                getDefaultContentSize()
            }
            applyContentSize(newWidth, newHeight)
            if (resetPosition && !freeformConfig.isHangUp) {
                positionNewWindow()
                updateWindowLayout()
            }
            makeSureFreeformInScreen()
        }
    }

    private fun hostWidth() = FreeformWindowManager.getHostWidth().takeIf { it > 0 }
        ?: defaultDisplayWidth

    private fun hostHeight() = FreeformWindowManager.getHostHeight().takeIf { it > 0 }
        ?: defaultDisplayHeight

    private fun getSafeArea(): Rect {
        val windowInsets = FreeformWindowManager.getHostWindowInsets()
            ?: windowManager.currentWindowMetrics.windowInsets
        val insets = windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        return Rect(
            insets.left, insets.top,
            defaultDisplayWidth - insets.right, defaultDisplayHeight - insets.bottom,
        )
    }

    private fun constrainSize(
        width: Int,
        height: Int,
        safeArea: Rect = getSafeArea(),
        maxWidth: Int = safeArea.width(),
        maxHeight: Int = safeArea.height() - captionHeight(),
    ): Pair<Int, Int> {
        val widthLimit = min(maxWidth, safeArea.width()).coerceAtLeast(1)
        val heightLimit = min(maxHeight, safeArea.height() - captionHeight()).coerceAtLeast(1)
        val minWidth = min(MIN_WINDOW_WIDTH_DP.dpToPx(context).roundToInt(), widthLimit)
        val minHeight = min(MIN_WINDOW_HEIGHT_DP.dpToPx(context).roundToInt(), heightLimit)
        return width.coerceIn(minWidth, widthLimit) to height.coerceIn(minHeight, heightLimit)
    }

    private fun captionHeight(): Int =
        if (::topBarView.isInitialized) topBarView.layoutParams.height.coerceAtLeast(0)
        else 28.dpToPx(context).roundToInt()

    private fun positionNewWindow() {
        val area = getSafeArea()
        val width = freeformConfig.width
        val height = freeformConfig.height + captionHeight()
        val left = if (isDisplayLandscape()) {
            min(area.left + LANDSCAPE_WINDOW_MARGIN_DP.dpToPx(context).roundToInt(), area.right - width)
                .coerceAtLeast(area.left)
        } else {
            area.left + (area.width() - width) / 2
        }
        val top = area.top + (area.height() - height) / 2
        windowParams.x = left - (defaultDisplayWidth - width) / 2
        windowParams.y = top - (defaultDisplayHeight - height) / 2
    }

    private fun setContentSize(width: Int, height: Int) {
        freeformRootView.layoutParams = freeformRootView.layoutParams.apply {
            this.width = width
            this.height = height
        }
    }

    private fun isDisplayLandscape(): Boolean = defaultDisplayWidth > defaultDisplayHeight

    private fun Int.toFixedLandscape(): Boolean? = when {
        ActivityInfo.isFixedOrientationLandscape(this) -> true
        ActivityInfo.isFixedOrientationPortrait(this) -> false
        else -> null
    }

    private fun updateVirtualDisplaySize() {
        val width = freeformConfig.width
        val height = freeformConfig.height
        val shortSide = min(defaultDisplayWidth, defaultDisplayHeight)
        val longSide = max(defaultDisplayWidth, defaultDisplayHeight)
        val maxWidth = if (width > height) longSide else shortSide
        val maxHeight = if (width > height) shortSide else longSide
        val scale = min(maxWidth.toFloat() / width, maxHeight.toFloat() / height)
        freeformConfig.freeformWidth = (width * scale).roundToInt().coerceAtLeast(1)
        freeformConfig.freeformHeight = (height * scale).roundToInt().coerceAtLeast(1)
    }

    private fun updateInputDisplaySize() {
        val display = displayManager?.getDisplay(displayId) ?: return
        val info = DisplayInfo()
        if (display.getDisplayInfo(info)) {
            inputDisplayWidth = info.logicalWidth
            inputDisplayHeight = info.logicalHeight
        }
    }

    @SuppressLint("WrongConstant")
    private fun addFreeformView(): Boolean {
        dlog(TAG, "addFreeformView")
        val tmpFreeformLayout = resourceHolder.getLayout(FREEFORM_LAYOUT)!! ?: return false
        freeformLayout = tmpFreeformLayout
        freeformRootView = resourceHolder.getLayoutChildViewByTag<FrameLayout>(freeformLayout, "freeform_root") ?: return false
        veilView = resourceHolder.getLayoutChildViewByTag<FrameLayout>(freeformLayout, "veilView") ?: return false
        topBarView = resourceHolder.getLayoutChildViewByTag(freeformLayout, "topBarView") ?: return false
        minimizedIconContainer = resourceHolder.getLayoutChildViewByTag(freeformLayout, "minimizedIconContainer") ?: return false
        minimizedIconImage = resourceHolder.getLayoutChildViewByTag(freeformLayout, "minimizedIconImage") ?: return false
        val moveTouchListener = MoveTouchListener(this)
        topBarView.setOnTouchListener(moveTouchListener)
        val appIconView = resourceHolder.getLayoutChildViewByTag<ImageView>(freeformLayout, "appIcon") ?: return false
        val packageNameView = resourceHolder.getLayoutChildViewByTag<TextView>(freeformLayout, "packageName") ?: return false
        val maximizeView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "maximizeView") ?: return false
        val minimizeView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "minimizeView") ?: return false
        val pinView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "pinView") ?: return false
        val leftScaleView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "leftScaleView") ?: return false
        val rightScaleView = resourceHolder.getLayoutChildViewByTag<View>(freeformLayout, "rightScaleView") ?: return false
        val veilAppIconView = resourceHolder.getLayoutChildViewByTag<ImageView>(freeformLayout, "veilAppIcon") ?: return false
        veilAppIconView.setImageDrawable(appIcon)
        appIconView.setImageDrawable(appIcon)
        packageNameView.text = appPackageName
        minimizeView.setOnClickListener(LeftViewClickListener(this))
        if (isSidebarAllApps()) {
            maximizeView.visibility = View.GONE
            pinView.visibility = View.GONE
        } else {
            maximizeView.setOnClickListener(MaximizeClickListener(this))
            pinView.setOnClickListener(PinClickListener(this))
        }
        leftScaleView.setOnTouchListener(ScaleTouchListener(this, false))
        rightScaleView.setOnTouchListener(ScaleTouchListener(this))

        freeformView = FreeformTextureView(context).apply {
            setOnTouchListener(this@FreeformWindow)
            surfaceTextureListener = this@FreeformWindow
        }
        freeformRootView.layoutParams = freeformRootView.layoutParams.apply {
            width = freeformConfig.width
            height = freeformConfig.height
        }
        freeformRootView.addView(freeformView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        windowParams.apply {
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            flags = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            format = PixelFormat.RGBA_8888
            windowAnimations = android.R.style.Animation_Dialog
        }
        positionNewWindow()
        runCatching {
            check(FreeformWindowManager.attachWindowView(this))
            readDefaultDisplayInfo()?.let { updateDefaultDisplaySize(it) }
            displayManager?.registerDisplayListener(displayListener, handler)
            windowManagerInt.registerDisplaySecureContentListener(this)
        }.onFailure {
            Slog.e(TAG, "addView failed: $it")
            return false
        }
        return true
    }

    /**
     * Called in system handler
     */
    @SuppressLint("ClickableViewAccessibility")
    fun handleHangUp() {
        dlog(TAG, "handleHangUp isHangUp=${freeformConfig.isHangUp}")
        if (hangUpAnimationRunning) return
        if (freeformConfig.isHangUp) {
            hangUpAnimationRunning = true
            FreeformAnimation.scaleOut(freeformLayout, 120) {
                restoreFromMinimized()
                FreeformAnimation.scaleIn(freeformLayout, 180) {
                    hangUpAnimationRunning = false
                }
            }
        } else {
            hangUpAnimationRunning = true
            FreeformAnimation.scaleOut(freeformLayout, 150) {
                minimizeToIcon()
                FreeformAnimation.scaleIn(freeformLayout, 180) {
                    hangUpAnimationRunning = false
                }
            }
        }
    }

    private fun restoreFromMinimized() {
        freeformConfig.apply {
            inHangUpX = windowParams.x
            inHangUpY = windowParams.y
        }
        windowParams.apply {
            x = freeformConfig.notInHangUpX
            y = freeformConfig.notInHangUpY
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            flags = flags or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        }
        freeformRootView.layoutParams = freeformRootView.layoutParams.apply {
            width = freeformConfig.width
            height = freeformConfig.height
        }
        updateWindowLayout()
        minimizedIconContainer.setOnTouchListener(null)
        minimizedIconContainer.visibility = View.GONE
        freeformRootView.visibility = View.VISIBLE
        topBarView.visibility = View.VISIBLE
        freeformConfig.isHangUp = false
        makeSureFreeformInScreen()
        freeformView.setOnTouchListener(this)
    }

    private fun minimizeToIcon() {
        freeformConfig.apply {
            notInHangUpX = windowParams.x
            notInHangUpY = windowParams.y
        }
        topBarView.visibility = View.GONE
        freeformRootView.visibility = View.GONE
        minimizedIconContainer.visibility = View.VISIBLE
        minimizedIconContainer.setOnTouchListener(MinimizedIconTouchListener(this))
        windowParams.flags = windowParams.flags xor WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        freeformConfig.isHangUp = true
        toMinimizedIcon()
    }

    /**
     * Called in system handler
     */
    fun toMinimizedIcon() {
        val appIcon =
            runCatching { context.packageManager.getApplicationIcon(appConfig.packageName) }
            .getOrElse { err ->
                Slog.e(TAG, "failed to load app icon: $err")
                context.packageManager.defaultActivityIcon
            }
        val containerWidth = MINIMIZED_CONTAINER_WIDTH_DP.dpToPx(context).roundToInt()
        val containerHeight = MINIMIZED_CONTAINER_HEIGHT_DP.dpToPx(context).roundToInt()
        val peekOffset = MINIMIZED_PEEK_OFFSET_DP.dpToPx(context).roundToInt()
        val displayWidth = getFreeformDisplayWidth()
        val displayHeight = getFreeformDisplayHeight()
        val minX = -displayWidth / 2 + containerWidth / 2
        val maxX = displayWidth / 2 - containerWidth / 2
        val minY = -displayHeight / 2 + containerHeight / 2
        val maxY = displayHeight / 2 - containerHeight / 2
        minimizedIconImage.setImageDrawable(appIcon)
        windowParams.apply {
            width = containerWidth
            height = containerHeight
            x = if (freeformConfig.inHangUpX != -1) {
                freeformConfig.inHangUpX.coerceIn(minX, maxX + peekOffset)
            } else {
                maxX + peekOffset
            }
            y = if (freeformConfig.inHangUpY != -1) {
                freeformConfig.inHangUpY.coerceIn(minY, maxY)
            } else {
                (-displayHeight / 2 * 0.7).roundToInt().coerceIn(minY, maxY)
            }
        }
        runCatching { updateWindowLayout() }
            .onFailure { Slog.e(TAG, "$it") }
    }

    private fun getFreeformDisplayWidth(): Int {
        context.display.getDisplayInfo(defaultDisplayInfo)
        return defaultDisplayInfo.logicalWidth.takeIf { it > 0 }
            ?: defaultDisplayWidth
    }

    fun getFreeformDisplayHeight(): Int {
        context.display.getDisplayInfo(defaultDisplayInfo)
        return defaultDisplayInfo.logicalHeight.takeIf { it > 0 }
            ?: defaultDisplayHeight
    }

    private fun readDefaultDisplayInfo(): DisplayInfo? {
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val info = DisplayInfo()
        return if (display.getDisplayInfo(info)) info else null
    }

    private fun updateDefaultDisplaySize(info: DisplayInfo) {
        defaultDisplayInfo.copyFrom(info)
        defaultDisplayRotation = info.rotation
        defaultDisplayWidth = info.logicalWidth.takeIf { it > 0 }
            ?: context.resources.displayMetrics.widthPixels
        defaultDisplayHeight = info.logicalHeight.takeIf { it > 0 }
            ?: context.resources.displayMetrics.heightPixels
    }

    /**
     * Called in uiHandler
     */
    fun makeSureFreeformInScreen() {
        if (destroyed || freeformConfig.isHangUp) return
        val safeArea = getSafeArea()
        val width = freeformRootView.layoutParams.width
        val height = freeformRootView.layoutParams.height
        val (boundedWidth, boundedHeight) = constrainSize(width, height, safeArea)
        if (width != boundedWidth || height != boundedHeight) {
            applyContentSize(boundedWidth, boundedHeight)
        }

        val outerHeight = boundedHeight + captionHeight()
        val centerLeft = (hostWidth() - boundedWidth) / 2
        val centerTop = (hostHeight() - outerHeight) / 2
        val minX = safeArea.left - centerLeft
        val maxX = (safeArea.right - boundedWidth - centerLeft).coerceAtLeast(minX)
        val minY = safeArea.top - centerTop
        val maxY = (safeArea.bottom - outerHeight - centerTop).coerceAtLeast(minY)
        val x = windowParams.x.coerceIn(minX, maxX)
        val y = windowParams.y.coerceIn(minY, maxY)
        if (windowParams.x != x) {
            FreeformAnimation.moveInScreenAnimator(windowParams.x, x, 300, true, this)
        }
        if (windowParams.y != y) {
            FreeformAnimation.moveInScreenAnimator(windowParams.y, y, 300, false, this)
        }
    }

    private fun applyContentSize(width: Int, height: Int) {
        setContentSize(width, height)
        freeformConfig.width = width
        freeformConfig.height = height
        if (!freeformConfig.isHangUp) updateWindowLayout()

        updateVirtualDisplaySize()
        val generation = ++resizeGeneration
        val displayWidth = freeformConfig.freeformWidth
        val displayHeight = freeformConfig.freeformHeight
        if (!displayCreationRequested) {
            revealResizedContent()
            return
        }

        val density = freeformConfig.densityDpi
        val texture = freeformView.surfaceTexture
        workerHandler.post {
            if (destroyed) return@post
            runCatching {
                texture?.setDefaultBufferSize(displayWidth, displayHeight)
                LMOFreeformServiceHolder.resizeFreeform(this, displayWidth, displayHeight, density)
            }.onFailure { Slog.w(TAG, "Could not resize freeform display", it) }
            handler.postDelayed({
                if (generation == resizeGeneration) revealResizedContent()
            }, 250)
        }
    }

    private fun isSidebarAllApps(): Boolean =
        appConfig.packageName == SIDEBAR_PACKAGE && appConfig.activityName == ALL_APP_ACTIVITY

    fun getFreeformId(): String {
        return appConfig.id
    }

    /**
     * Runs [action] on the thread that owns this window's views.
     */
    fun postOnHandler(action: FreeformWindow.() -> Unit) {
        handler.post { action() }
    }

    fun postOnHandlerDelayed(delayMs: Long, action: FreeformWindow.() -> Unit) {
        handler.postDelayed({ action() }, delayMs)
    }

    /**
     * Runs [action] off the window handler, for calls that can block. See [workerThread].
     */
    fun postOnWorkerHandler(action: FreeformWindow.() -> Unit) {
        workerHandler.post { action() }
    }

    fun showExistingWindow(taskId: Int): Boolean {
        if (destroyed || (taskId != ActivityTaskManager.INVALID_TASK_ID &&
                taskId != appConfig.taskId && taskId != freeformTaskStackListener?.taskId)) {
            return false
        }
        if (::freeformLayout.isInitialized) {
            if (freeformConfig.isHangUp) handleHangUp()
            FreeformWindowManager.bringToFront(this)
        }
        return true
    }

    fun close() {
        destroy("Closing freeform window", shouldRemoveTask = true)
    }

    @JvmOverloads
    fun destroy(
        callReason: String,
        shouldRemoveTask: Boolean = false,
        delayDisplayRelease: Boolean = false,
    ) {
        if (!handler.looper.isCurrentThread) {
            handler.post { destroy(callReason, shouldRemoveTask, delayDisplayRelease) }
            return
        }
        if (destroyed) return
        destroyed = true
        Slog.i(TAG, "destroy ${getFreeformId()}, displayId=$displayId callReason: $callReason")

        FreeformWindowManager.removeWindow(this)
        displayManager?.unregisterDisplayListener(displayListener)
        windowManagerInt.unregisterDisplaySecureContentListener(this)
        if (::freeformLayout.isInitialized) {
            // Stop interaction immediately while keeping the texture alive until display teardown.
            freeformLayout.visibility = View.INVISIBLE
            (freeformLayout.parent as? View)?.requestLayout()
        }

        val listener = freeformTaskStackListener
        freeformTaskStackListener = null
        workerHandler.postDelayed({
            if (listener != null) {
                runCatching {
                    val taskManager = SystemServiceHolder.activityTaskManager
                    taskManager.unregisterTaskStackListener(listener)
                    val taskId = listener.taskId
                    if (shouldRemoveTask && taskId != ActivityTaskManager.INVALID_TASK_ID) {
                        taskManager.removeTask(taskId)
                    }
                }.onFailure { Slog.e(TAG, "Could not clean up freeform task", it) }
            }
            runCatching {
                LMOFreeformServiceHolder.releaseFreeform(this@FreeformWindow)
            }.onFailure { Slog.e(TAG, "Could not release freeform display", it) }
            handler.post {
                if (::freeformLayout.isInitialized) {
                    runCatching {
                        FreeformWindowManager.detachWindowView(this@FreeformWindow)
                    }.onFailure { Slog.e(TAG, "Could not detach freeform window", it) }
                }
            }
            workerThread.quitSafely()
        }, if (delayDisplayRelease) DISPLAY_RELEASE_DELAY_MS else 0)
    }

    private fun extractPackageInfo() {
        try {
            val pm = context.packageManager
            val ai = pm.getApplicationInfo(appConfig.packageName, 0)
            appPackageName = pm.getApplicationLabel(ai).toString()
            appIcon = pm.getApplicationIcon(ai)
        } catch (e: Exception) {
            Slog.e(TAG, "Failed to retrieve app info: ${e.message}")
            appPackageName = ""
            appIcon = null
        }
        val requestedOrientation = runCatching {
            context.packageManager.getActivityInfo(
                ComponentName(appConfig.packageName, appConfig.activityName),
                0
            ).screenOrientation
        }.getOrElse { error ->
            dlog(TAG, "Failed to determine initial activity orientation: $error")
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        appIsLandscape = requestedOrientation.toFixedLandscape() == true
    }
}
