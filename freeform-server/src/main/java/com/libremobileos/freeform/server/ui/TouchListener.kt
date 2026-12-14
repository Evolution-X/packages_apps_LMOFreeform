package com.libremobileos.freeform.server.ui

import android.annotation.SuppressLint
import android.util.Slog
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.libremobileos.freeform.server.LMOFreeformServiceHolder
import com.libremobileos.freeform.server.SystemServiceHolder
import kotlin.math.abs
import kotlin.math.roundToInt

class MoveTouchListener(
    private val window: FreeformWindow
) : View.OnTouchListener{
    private var startX = 0.0f
    private var startY = 0.0f
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                window.bringToFront()
                startX = event.rawX
                startY = event.rawY
            }
            MotionEvent.ACTION_MOVE -> {
                window.windowParams.apply {
                    x = (x + event.rawX - startX).roundToInt()
                    y = (y + event.rawY - startY).roundToInt()
                }
                window.updateWindowLayout()
                startX = event.rawX
                startY = event.rawY
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                window.makeSureFreeformInScreen()
            }
        }
        return true
    }
}

class LeftViewClickListener(private val window: FreeformWindow) : View.OnClickListener {
    override fun onClick(v: View) {
        window.bringToFront()
        window.close()
    }

}

/**
 * maximize freeform screen
 */
class MaximizeClickListener(private val window: FreeformWindow): View.OnClickListener {
    companion object {
        private const val TAG = "LMOFreeform/TouchListener"
    }
    override fun onClick(v: View) {
        window.bringToFront()
        if (null != window.freeformTaskStackListener) {
            val taskId = window.freeformTaskStackListener!!.taskId
            if (taskId == -1) {
                Slog.e(TAG, "taskId is -1, cannot move")
                return
            }
            window.postOnWorkerHandler {
                runCatching { SystemServiceHolder.activityTaskManager.moveRootTaskToDisplay(taskId, Display.DEFAULT_DISPLAY) }
                    .onFailure { Slog.e(TAG, "moveRootTaskToDisplay failed: $it") }
            }
        }
    }
}

/**
 * Pin freeform
 */
class PinClickListener(private val window: FreeformWindow): View.OnClickListener {
    override fun onClick(v: View) {
        window.bringToFront()
        window.postOnHandler {
            // hangup
            handleHangUp()
        }
    }
}

class RightViewClickListener(private val displayId: Int) : View.OnClickListener {
    override fun onClick(v: View) {
        LMOFreeformServiceHolder.back(displayId)
    }
}

class ScaleTouchListener(private val window: FreeformWindow, private val isRight: Boolean = true): View.OnTouchListener {
    private var startX = 0.0f
    private var startY = 0.0f
    private var resizePointerId = MotionEvent.INVALID_POINTER_ID
    private var startWidth = 0
    private var startHeight = 0
    private var startLayoutWidth = 0
    private var startLayoutHeight = 0
    private var startWindowX = 0
    private var startWindowY = 0
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                window.bringToFront()
                startX = event.rawX
                startY = event.rawY
                resizePointerId = event.getPointerId(0)
                startWidth = window.freeformRootView.layoutParams.width
                startHeight = window.freeformRootView.layoutParams.height
                startLayoutWidth = window.freeformLayout.width.takeIf { it > 0 } ?: startWidth
                startLayoutHeight = window.freeformLayout.height.takeIf { it > 0 } ?: startHeight
                startWindowX = window.windowParams.x
                startWindowY = window.windowParams.y
                window.beginResize()
            }
            MotionEvent.ACTION_MOVE -> {
                val pointerIndex = event.findPointerIndex(resizePointerId)
                if (pointerIndex == -1) return true
                val rawX = event.getRawX(pointerIndex)
                val xDelta = if (isRight) rawX - startX else startX - rawX
                window.resizeFreeformTo(
                    startWidth + xDelta,
                    startHeight + event.getRawY(pointerIndex) - startY,
                    isRight,
                    startWidth,
                    startHeight,
                    startLayoutWidth,
                    startLayoutHeight,
                    startWindowX,
                    startWindowY
                )
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == resizePointerId) {
                    resizePointerId = MotionEvent.INVALID_POINTER_ID
                    window.finishResize()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (resizePointerId != MotionEvent.INVALID_POINTER_ID) {
                    resizePointerId = MotionEvent.INVALID_POINTER_ID
                    window.cancelResize(startWidth, startHeight, startWindowX, startWindowY)
                }
            }
        }
        return true
    }
}

class MinimizedIconTouchListener(private val window: FreeformWindow) : View.OnTouchListener {
    private var startRawY = 0f
    private var startWindowY = 0
    private var hasMoved = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                window.bringToFront()
                startRawY = event.rawY
                startWindowY = window.windowParams.y
                hasMoved = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.rawY - startRawY
                if (abs(dy) > ViewConfiguration.get(v.context).scaledTouchSlop) {
                    hasMoved = true
                }
                val iconSizePx = window.windowParams.height
                val displayHeight = window.getFreeformDisplayHeight()
                val maxY = displayHeight / 2 - iconSizePx / 2
                val minY = -(displayHeight / 2 - iconSizePx / 2)
                window.windowParams.apply {
                    y = (startWindowY + dy).roundToInt().coerceIn(minY, maxY)
                }
                window.updateWindowLayout()
            }
            MotionEvent.ACTION_UP -> {
                if (!hasMoved) {
                    window.postOnHandler { handleHangUp() }
                }
            }
        }
        return true
    }
}
