package com.example.autoclicker

import android.content.Context
import android.widget.ImageButton
import android.widget.LinearLayout

/**
 * 1.5 界面统一：悬浮层与应用内共用同一套配色和矢量图标。
 * 图标均为 res/drawable 下的矢量图（播放/暂停/录制等填充式，
 * 其余线条式），不再用 Unicode 符号，避免不同 ROM 字体渲染不一致。
 * 颜色与 res/values/colors.xml 保持一致，改色时两处同步。
 */
object UiStyle {
    const val PRIMARY = 0xFF1FA855.toInt()
    const val PRIMARY_DARK = 0xFF137A3D.toInt()
    const val TEXT_PRIMARY = 0xFF16211A.toInt()
    const val TEXT_SECONDARY = 0xFF647268.toInt()
    const val ICON_TINT = 0xFF2B3A30.toInt()
    const val DANGER = 0xFFE5484D.toInt()
    const val DIVIDER = 0xFFDFE7E1.toInt()
    const val WHITE = 0xFFFFFFFF.toInt()

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /**
     * 悬浮层图标按钮：44dp 点击区、矢量图标、圆形按压底色。
     * tint 决定图标颜色（默认深灰绿，播放/录制等状态色单独传）。
     */
    fun iconButton(
        context: Context,
        iconRes: Int,
        desc: String,
        tint: Int = ICON_TINT,
        sizeDp: Int = 44,
        iconPaddingDp: Int = 11
    ): ImageButton = ImageButton(context).apply {
        setImageResource(iconRes)
        setColorFilter(tint)
        contentDescription = desc
        setBackgroundResource(R.drawable.icon_btn_bg)
        // 显式定宽高 + FIT_CENTER 缩放图标：只设 minimumWidth 时实际大小由
        // 24dp 图标+内边距决定，小/正常/大三档几乎没区别（1.7.7 修复）
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        val pad = dp(context, iconPaddingDp)
        setPadding(pad, pad, pad, pad)
        val sizePx = dp(context, sizeDp)
        layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
        minimumWidth = sizePx
        minimumHeight = sizePx
    }
}
