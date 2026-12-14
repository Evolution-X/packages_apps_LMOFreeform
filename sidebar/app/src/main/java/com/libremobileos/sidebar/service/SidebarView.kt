package com.libremobileos.sidebar.service

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.android.internal.graphics.ColorUtils
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.ui.theme.SidebarTheme
import com.libremobileos.sidebar.utils.Logger
import java.util.function.Consumer
import kotlin.math.roundToInt

/**
 * @author KindBrave
 * @since 2023/9/26
 */
class SidebarView(
    private val context: Context,
    private val viewModel: ServiceViewModel,
    private val callback: Callback
) : SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle get() = lifecycleRegistry

    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    private val composeView: View
    private val windowView: FrameLayout
    private var sidebarPositionX = 0
    private var sidebarPositionY = 0
    private var isShowing = false
    private var isRemoved = false
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val layoutParams = LayoutParams()
    private val logger = Logger(TAG)
    private val handler = Handler(Looper.getMainLooper())

    private val sharedPrefs by lazy {
        context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
    }

    private val cornerRadius: Float
        get() = sharedPrefs.getFloat(
            SidebarService.SIDEBAR_CORNER_RADIUS, SidebarService.DEFAULT_CORNER_RADIUS,
        ) * context.resources.displayMetrics.density

    companion object {
        private const val OFFSET_X = 90
        // Match the system volume controls' backdrop blur.
        private const val DRAWER_BLUR_DP = 34
        private const val SHADOW_ELEVATION_DP = 8
        private const val SHADOW_PADDING_DP = 12
        private const val PACKAGE = "com.libremobileos.freeform"
        private const val ACTION = "com.libremobileos.freeform.START_FREEFORM"
        private const val TAG = "SidebarView"
    }

    init {
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        composeView = object : AbstractComposeView(context) {
            private val tintLayer = GradientDrawable()
            private var blurLayer: BackgroundBlurDrawable? = null
            private val blurListener = Consumer<Boolean> { updatePanelTint(it) }

            private val backCallback = OnBackInvokedCallback {
                logger.d("onBackInvoked")
                removeView()
            }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                val blur = viewRootImpl?.createBackgroundBlurDrawable()
                blurLayer = blur
                background = if (blur == null) tintLayer else LayerDrawable(arrayOf(blur, tintLayer))
                updatePanelShape()
                updatePanelTint(windowManager.isCrossWindowBlurEnabled)
                windowManager.addCrossWindowBlurEnabledListener(context.mainExecutor, blurListener)

                isFocusable = true
                isFocusableInTouchMode = true
                requestFocus()
                val dispatcher = findOnBackInvokedDispatcher()
                if (dispatcher == null) {
                    logger.e("no OnBackInvokedDispatcher after attach")
                    return
                }
                dispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    backCallback
                )
            }

            override fun onDetachedFromWindow() {
                windowManager.removeCrossWindowBlurEnabledListener(blurListener)
                blurLayer?.setVisible(false, false)
                blurLayer = null
                findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(backCallback)
                super.onDetachedFromWindow()
            }

            override fun onConfigurationChanged(newConfig: Configuration) {
                super.onConfigurationChanged(newConfig)
                updatePanelShape()
                updatePanelTint(windowManager.isCrossWindowBlurEnabled)
            }

            private fun updatePanelShape() {
                val radius = cornerRadius
                tintLayer.cornerRadius = radius
                blurLayer?.apply {
                    setCornerRadius(radius)
                    setBlurRadius((DRAWER_BLUR_DP * resources.displayMetrics.density).roundToInt())
                }
                invalidateOutline()
            }

            private fun updatePanelTint(blurEnabled: Boolean) {
                val useBlur = blurLayer != null && blurEnabled && ActivityManager.isHighEndGfx()
                blurLayer?.setVisible(useBlur, false)
                val color = if (useBlur) {
                    val panel = ColorUtils.compositeColors(
                        context.getColor(com.android.internal.R.color.shade_panel_fg),
                        context.getColor(com.android.internal.R.color.shade_panel_bg),
                    )
                    ColorUtils.compositeColors(
                        context.getColor(com.android.internal.R.color.customColorSurfaceEffect0),
                        panel,
                    )
                } else {
                    context.getColor(com.android.internal.R.color.shade_panel_fallback)
                }
                val opacity = sharedPrefs.getFloat(
                    SidebarService.SIDEBAR_BACKGROUND_TRANSPARENCY, SidebarService.DEFAULT_DRAWER_OPACITY,
                ).coerceIn(0f, 1f)
                tintLayer.setColor(
                    ColorUtils.setAlphaComponent(color, (Color.alpha(color) * opacity).roundToInt())
                )
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) {
                        logger.d("KEYCODE_BACK")
                        removeView()
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            @Composable
            override fun Content() {
                SidebarTheme {
                    SidebarComposeView(
                        viewModel = viewModel,
                        launchApp = { launchAppInFreeform(it) },
                        closeSidebar = { removeView() },
                        modifier = Modifier.fillMaxHeight(),
                    )
                }
            }
        }.apply {
            setViewTreeLifecycleOwner(this@SidebarView)
            setViewTreeSavedStateRegistryOwner(this@SidebarView)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        }
        val showShadow = sharedPrefs.getBoolean(SidebarService.SIDEBAR_SHOW_SHADOW, true)
        val density = context.resources.displayMetrics.density
        val shadowPadding = if (showShadow) (SHADOW_PADDING_DP * density).roundToInt() else 0
        composeView.apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadius)
                }
            }
            clipToOutline = true
            if (showShadow) elevation = SHADOW_ELEVATION_DP * density
        }
        windowView = FrameLayout(context).apply {
            // Leave room for the rounded panel's shadow inside the overlay surface.
            clipChildren = false
            clipToPadding = false
            setPadding(shadowPadding, shadowPadding, shadowPadding, shadowPadding)
            addView(
                composeView,
                FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT),
            )
        }
    }

    private fun launchAppInFreeform(appInfo: AppInfo) {
        val intent = Intent(ACTION).apply {
            setPackage(PACKAGE)
            putExtra("packageName", appInfo.packageName)
            putExtra("activityName", appInfo.activityName)
            putExtra("userId", appInfo.userId)
        }
        context.sendBroadcast(intent)
        removeView()
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showView() {
        if (isShowing || isRemoved) return

        layoutParams.apply {
            type = LayoutParams.TYPE_APPLICATION_OVERLAY
            flags = LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    LayoutParams.FLAG_HARDWARE_ACCELERATED
            privateFlags = LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                    LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
            format = PixelFormat.RGBA_8888
            windowAnimations = android.R.style.Animation_Dialog
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
        }

        updateSidebarPosition()
        isShowing = true

        windowView.translationX = sidebarPositionX * 1.0f * 200
        val dismissOnTap = View.OnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                removeView()
                true
            } else {
                event.action == MotionEvent.ACTION_DOWN
            }
        }
        composeView.setOnTouchListener(dismissOnTap)
        windowView.setOnTouchListener(dismissOnTap)

        handler.post {
            if (isRemoved) return@post
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME) // this also emits ON_START
            runCatching {
                windowManager.addView(windowView, layoutParams)
                windowView.animate().translationX(0f).setDuration(300).start()
            }.onFailure {
                logger.e("wm.addView failed, bail out", it)
                removeView()
            }
        }
    }

    fun removeView() {
        if (isRemoved) return

        logger.d("removeView")
        isRemoved = true
        isShowing = false
        handler.post {
            runCatching {
                if (windowView.parent != null) windowManager.removeViewImmediate(windowView)
            }.onFailure {
                logger.e("wm.removeViewImmediate failed", it)
            }
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            callback.onRemove()
        }
    }

    fun updateSidebarPosition() {
        val screenWidth = context.resources.displayMetrics.widthPixels
        val screenHeight = context.resources.displayMetrics.heightPixels
        val sidebarHeight = if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
            screenHeight / 3
        } else {
            (screenHeight * 0.8f).roundToInt()
        }

        sidebarPositionX = sharedPrefs.getInt(SidebarService.SIDELINE_POSITION_X, 1)
        sidebarPositionY = if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
            sharedPrefs.getInt(SidebarService.SIDELINE_POSITION_Y_PORTRAIT, -screenHeight / 6)
        } else {
            0
        }

        layoutParams.apply {
            width = LayoutParams.WRAP_CONTENT
            height = sidebarHeight + windowView.paddingTop + windowView.paddingBottom
            x = sidebarPositionX * (screenWidth / 2 - OFFSET_X)
            y = sidebarPositionY
        }

        logger.d("updateSidebarPosition: posX=$sidebarPositionX posY=$sidebarPositionY" +
                " lp.x=${layoutParams.x} lp.y=${layoutParams.y} height=${layoutParams.height}")

        if (isShowing) {
            handler.post {
                runCatching {
                    windowManager.updateViewLayout(windowView, layoutParams)
                }.onFailure { e ->
                    logger.e("failed to updateViewLayout: ${e.message}")
                }
            }
        }
    }

    interface Callback {
        fun onRemove()
    }
}
