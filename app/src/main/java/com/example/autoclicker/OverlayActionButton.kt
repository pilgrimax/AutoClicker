package com.example.autoclicker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * 浮窗关键操作按钮：不依赖 ImageButton 的 drawable/着色器状态，直接在
 * onDraw 中绘制播放三角、停止方块和关闭叉，并在 ACTION_UP 直接执行动作。
 * 这样图标与真实任务状态不会因为旧视图、共享 Drawable 或 ROM 点击实现而脱节。
 */
class OverlayActionButton(
    context: Context,
    val action: Action
) : View(context) {

    enum class Action { PLAY_STOP, CLOSE }

    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.4f * density
    }
    private val bounds = RectF()
    private val triangle = Path()
    private var pressed = false
    private var running = false

    init {
        isClickable = true
        isFocusable = false
        contentDescription = if (action == Action.CLOSE) "关闭悬浮窗" else "开始连点器"
        setOnClickListener { performAction() }
    }

    fun setRunning(value: Boolean) {
        if (running == value) return
        running = value
        contentDescription = if (action == Action.PLAY_STOP) {
            if (value) "停止连点器" else "开始连点器"
        } else {
            "关闭悬浮窗"
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(width, height) / 2f - 1f * density
        val color = when {
            pressed -> if (running) 0xFFB82F35.toInt() else 0xFFD6DED8.toInt()
            running -> UiStyle.DANGER
            else -> Color.TRANSPARENT
        }
        if (color != Color.TRANSPARENT) {
            fillPaint.color = color
            canvas.drawCircle(cx, cy, radius, fillPaint)
        }
        if (action == Action.PLAY_STOP) {
            fillPaint.color = if (running) UiStyle.WHITE else UiStyle.PRIMARY_DARK
            if (running) {
                val half = minOf(width, height) * 0.24f
                canvas.drawRect(cx - half, cy - half, cx + half, cy + half, fillPaint)
            } else {
                triangle.reset()
                triangle.moveTo(cx - minOf(width, height) * 0.18f, cy - minOf(width, height) * 0.27f)
                triangle.lineTo(cx + minOf(width, height) * 0.29f, cy)
                triangle.lineTo(cx - minOf(width, height) * 0.18f, cy + minOf(width, height) * 0.27f)
                triangle.close()
                canvas.drawPath(triangle, fillPaint)
            }
        } else {
            strokePaint.color = UiStyle.ICON_TINT
            val reach = minOf(width, height) * 0.23f
            canvas.drawLine(cx - reach, cy - reach, cx + reach, cy + reach, strokePaint)
            canvas.drawLine(cx + reach, cy - reach, cx - reach, cy + reach, strokePaint)
        }
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                pressed = true
                invalidate()
                return true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                val inside = bounds.contains(event.x, event.y)
                if (pressed != inside) {
                    pressed = inside
                    invalidate()
                }
                return true
            }
            android.view.MotionEvent.ACTION_UP -> {
                val inside = bounds.contains(event.x, event.y)
                pressed = false
                invalidate()
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                if (inside) {
                    performClick()
                    return true
                }
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                pressed = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        bounds.set(0f, 0f, w.toFloat(), h.toFloat())
    }

    private fun performAction() {
        if (action == Action.CLOSE) {
            AppLog.append("浮窗：点击关闭按钮")
            OverlayController.closeFromButton()
        } else {
            AppLog.append("浮窗：点击${if (running) "停止" else "开始"}按钮，running=$running")
            OverlayController.playFromButton()
        }
    }
}
