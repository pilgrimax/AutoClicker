package com.example.autoclicker

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.PopupMenu

/** 连点器和录制器共用同一份右上角菜单与常见问题内容。 */
object MenuHelper {
    fun showMoreMenu(
        activity: Activity,
        anchor: View,
        onUpdate: () -> Unit,
        onLog: () -> Unit
    ) {
        PopupMenu(activity, anchor).apply {
            menu.add(0, 1, 0, "应用更新")
            menu.add(0, 2, 1, "日志")
            menu.add(0, 3, 2, "常见问题")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> { onUpdate(); true }
                    2 -> { onLog(); true }
                    3 -> { showFaq(activity); true }
                    else -> false
                }
            }
        }.show()
    }

    fun showFaq(activity: Activity) {
        AlertDialog.Builder(activity)
            .setTitle("常见问题")
            .setMessage(
                "1. 点「启动连点器」没反应？\n" +
                    "先确认辅助功能已开启、悬浮窗权限已授予（本页「权限」区有状态和入口）；" +
                    "启动后左侧出现竖排悬浮工具条，点加号加点位、拖准星定位、点播放开始连点；" +
                    "连点器运行时播放按钮会变成「停止」按钮，需先点停止、再点 × 才能关闭悬浮窗。\n\n" +
                    "2. 辅助功能开关是灰的？\n" +
                    "侧载应用受「受限设置」限制：系统设置 → 应用 → 任务自动点击器 → " +
                    "权限管理 → 右上角菜单 →「允许应用获取权限」，再回辅助功能开启。\n\n" +
                    "3. 连点器和录制器有什么区别？\n" +
                    "连点器：多点位按周期/触摸/循环/随机距离参数重复点击，" +
                    "设置和存档在本页。录制器：多步骤脚本，可录制手势，" +
                    "也可点加号手动添加点击/上滑/下滑步骤，每行可编辑间隔、时长和坐标。" +
                    "两者都能定时启动（精确到秒）。\n\n" +
                    "4. 点位点不准？\n" +
                    "坐标是屏幕绝对坐标，横竖屏切换或改显示大小后要重新拖标记定位；" +
                    "通用设置里随机距离设为 0 可精确点击。\n\n" +
                    "5. 定时到点没执行？\n" +
                    "定时精确到秒，执行需要亮屏解锁，并把本应用加入电池优化" +
                    "白名单/允许自启动。主界面定时卡、脚本列表和录制窗的" +
                    "时钟图标都能设置，同一时刻只保留一个定时。\n\n" +
                    "6. 录制窗在其他应用里不见了？\n" +
                    "确认悬浮窗权限没被系统收回；部分国产 ROM 还要在系统管家" +
                    "允许「显示在其他应用上层」。回放执行时录制窗会关闭、" +
                    "只留底部「停止」按钮，结束自动恢复。\n\n" +
                    "7. 录制时目标应用为什么没反应？\n" +
                    "录制层会拦截触摸只做记录，不会传到目标应用（同类录制器通病）；" +
                    "停止录制并保存后，点播放才会按轨迹和间隔回放。\n\n" +
                    "8. 怎么更新到新版？\n" +
                    "右上角三点菜单点「应用更新」，再点「检查更新」，有新版会下载并弹系统安装确认。" +
                    "首次更新需按提示允许本应用「安装未知应用」。更新走系统会话安装，" +
                    "不会触发受限设置，脚本数据保留。下载好的更新包会保留，" +
                    "退出安装或安装失败后按钮会变为「继续安装」，点它直接安装、不用重新下载；" +
                    "若提示签名不一致，需按弹窗引导卸载旧版后重装（数据会丢）。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }
}
