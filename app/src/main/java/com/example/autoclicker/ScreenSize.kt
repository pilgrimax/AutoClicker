package com.example.autoclicker

import android.content.Context
import android.graphics.Point
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager

/**
 * 真实屏幕尺寸（物理像素，含状态栏/导航栏区域）。
 *
 * 录制坐标是 MotionEvent.rawX/rawY 的屏幕绝对坐标，回放
 * dispatchGesture 用的也是屏幕坐标；但 resources.displayMetrics
 * 在部分机型/手势导航下只报应用可用区域（扣掉导航栏等），
 * 拿它钳制坐标会把靠近屏幕底部/边缘的点位往里拉偏。
 * 这里取真实显示尺寸，并与 displayMetrics 取较大者兜底，
 * 保证钳制范围不小于录制坐标的坐标系。
 */
object ScreenSize {

    /** 返回 (宽, 高)，均为物理像素且至少为 1。 */
    fun realSize(context: Context): Pair<Int, Int> {
        val metrics = context.resources.displayMetrics
        var width = metrics.widthPixels
        var height = metrics.heightPixels
        try {
            val wm = context.applicationContext
                .getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                width = maxOf(width, bounds.width())
                height = maxOf(height, bounds.height())
            } else {
                @Suppress("DEPRECATION")
                val display = wm.defaultDisplay
                if (display != null) {
                    val real = DisplayMetrics()
                    @Suppress("DEPRECATION")
                    display.getRealMetrics(real)
                    width = maxOf(width, real.widthPixels)
                    height = maxOf(height, real.heightPixels)
                    val point = Point()
                    @Suppress("DEPRECATION")
                    display.getRealSize(point)
                    width = maxOf(width, point.x)
                    height = maxOf(height, point.y)
                }
            }
        } catch (_: Exception) {
            // 取不到真实尺寸时退回 displayMetrics，不挡主流程
        }
        return width.coerceAtLeast(1) to height.coerceAtLeast(1)
    }
}
