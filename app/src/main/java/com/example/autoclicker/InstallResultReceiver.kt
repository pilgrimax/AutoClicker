package com.example.autoclicker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast

/**
 * 接收 PackageInstaller 会话安装结果。
 * 系统需要用户确认时（STATUS_PENDING_USER_ACTION）拉起系统安装确认界面；
 * 成功/取消用 Toast 提示；失败且疑似签名冲突（STATUS_FAILURE_CONFLICT）
 * 时把主界面拉到前台弹窗引导卸载旧版后重装（见 MainActivity
 * handleInstallResultIntent），其余失败 Toast 说明原因。
 * 已下载的更新包保留在应用目录，失败后点「检查更新」可直接重试安装。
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
                        toast(
                            context,
                            "无法打开系统安装确认界面；更新包已保留，" +
                                "回应用点「检查更新」可直接重试安装"
                        )
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                toast(context, "更新安装成功，重新打开应用即为新版")
            }
            PackageInstaller.STATUS_FAILURE_CONFLICT -> {
                // 多为签名不一致：拉起主界面弹窗说明并提供卸载入口。
                // 后台启动 Activity 可能被国产 ROM 拦截，失败则 Toast 兜底，
                // 用户回应用再点「检查更新」也会走签名比对弹窗。
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                val mainIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(EXTRA_SIGNATURE_CONFLICT, true)
                }
                try {
                    context.startActivity(mainIntent)
                } catch (_: Exception) {
                    toast(
                        context,
                        "安装失败（多为签名不一致：新版与已安装版本签名不同，" +
                            "需卸载旧版后重装）" +
                            if (!message.isNullOrBlank()) "：$message" else ""
                    )
                }
            }
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                val hint = when (status) {
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                        "（与设备或已安装版本不兼容）"
                    PackageInstaller.STATUS_FAILURE_STORAGE ->
                        "（存储空间不足）"
                    PackageInstaller.STATUS_FAILURE_ABORTED ->
                        "（已取消安装，更新包已保留，点「检查更新」可直接重试）"
                    else -> "（更新包已保留，点「检查更新」可直接重试安装）"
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

        /** 主界面据此弹窗引导签名不一致时卸载旧版。 */
        const val EXTRA_SIGNATURE_CONFLICT =
            "com.example.autoclicker.extra.SIGNATURE_CONFLICT"
    }
}
