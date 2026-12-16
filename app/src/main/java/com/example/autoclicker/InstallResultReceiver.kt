package com.example.autoclicker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast

/**
 * 接收 PackageInstaller 会话安装结果。
 * 系统需要用户确认时（STATUS_PENDING_USER_ACTION）拉起系统安装确认界面；
 * 成功/失败用 Toast 提示。签名不一致等失败会带系统说明一并提示。
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE
        )
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmIntent = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(confirmIntent)
                    } catch (_: Exception) {
                        toast(context, "无法打开系统安装确认界面，请手动安装已下载的 APK")
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                toast(context, "更新安装成功，重新打开应用即为新版")
            }
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                val hint = when (status) {
                    PackageInstaller.STATUS_FAILURE_CONFLICT ->
                        "（多为签名不一致：新版与已安装版本签名不同，需卸载旧版后重装）"
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                        "（与设备或已安装版本不兼容）"
                    PackageInstaller.STATUS_FAILURE_STORAGE ->
                        "（存储空间不足）"
                    PackageInstaller.STATUS_FAILURE_ABORTED ->
                        "（已取消安装）"
                    else -> ""
                }
                toast(
                    context,
                    "安装失败$hint" + if (!message.isNullOrBlank()) "：$message" else ""
                )
            }
        }
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        const val ACTION_INSTALL_RESULT =
            "com.example.autoclicker.action.INSTALL_RESULT"
    }
}
