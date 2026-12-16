package com.example.autoclicker

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile

/**
 * 应用内更新：检查 GitHub 仓库 pilgrimax/AutoClicker 的最新 Release，
 * 有新版时下载 APK 附件，并通过 PackageInstaller 会话安装。
 *
 * 走系统会话安装（与 SAI 等安装器相同路径），更新后的应用不会被打上
 * 「受限设置」标记，辅助功能等敏感权限可继续开启。
 *
 * 发布约定（见 README「发布新版」）：
 * - Release 的 tag 形如 v1.6.1（可带 v 前缀），与 versionName 对应；
 * - Release 附件中至少有一个 .apk，或一个内含 .apk 的 .zip
 *   （可直接上传 GitHub Actions 的 artifact zip，内含 app-debug.apk）；
 *   同时有两者时优先下载 .apk；
 * - APK 必须与已安装版本同签名，否则系统会拒绝覆盖安装；
 *   安装前会比对签名，不一致时由界面引导卸载旧版后重装。
 *
 * 下载的更新包保存在应用内部目录 filesDir/updates（不是缓存目录，
 * 不会被系统清缓存清掉）：退出安装界面或安装失败后，再点检查更新
 * 若已有同版本下载包，直接复用安装、不重新下载。
 */
object AppUpdater {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/pilgrimax/AutoClicker/releases/latest"

    /** 一次检查的结果。 */
    sealed class CheckResult {
        /** 已是最新版。latestTag 为仓库最新 tag（无 Release 时为 null）。 */
        data class UpToDate(val latestTag: String?) : CheckResult()

        /** 有新版可下载。 */
        data class UpdateAvailable(val release: ReleaseInfo) : CheckResult()

        /** 检查失败（网络不通、接口限流、仓库尚无 Release 等），message 可直接展示。 */
        data class Failed(val message: String) : CheckResult()
    }

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val notes: String,
        /** 选中的 Release 附件下载地址（.apk，或内含 .apk 的 .zip）。 */
        val assetUrl: String,
        val assetName: String,
        val assetSizeBytes: Long,
        /** true 表示附件是 zip，下载后需先解压出其中的 APK。 */
        val isZipArchive: Boolean
    )

    /** 当前已安装版本号，如 "1.6.1"。取不到时返回 "未知"。 */
    fun currentVersionName(context: Context): String {
        return try {
            packageInfo(context).versionName ?: "未知"
        } catch (_: Exception) {
            "未知"
        }
    }

    /** 已下载的更新包。versionName 为包的版本号（文件名解析），file 为 APK 文件。 */
    data class CachedUpdate(val versionName: String, val file: File)

    /** 更新包保存目录：应用内部目录，退出安装/安装失败后仍保留。 */
    private fun updatesDir(context: Context): File =
        File(context.filesDir, "updates").apply { mkdirs() }

    private fun cachedFile(context: Context, versionName: String): File =
        File(updatesDir(context), "AutoClicker-$versionName.apk")

    /**
     * 找已下载的同版本更新包：文件存在、非空且校验通过才返回，
     * 否则返回 null（调用方走正常下载）。旧版本曾把更新包存在
     * cacheDir/updates，命中时迁移到 filesDir/updates 复用。
     */
    fun cachedApk(context: Context, versionName: String): File? {
        val target = cachedFile(context, versionName)
        if (!target.isFile || target.length() <= 0L) {
            val legacy = File(
                File(context.cacheDir, "updates"),
                "AutoClicker-$versionName.apk"
            )
            if (legacy.isFile && legacy.length() > 0L) {
                try {
                    legacy.copyTo(target, overwrite = true)
                    legacy.delete()
                } catch (_: Exception) {
                    // 迁移失败就当没有缓存，走重新下载
                    target.delete()
                }
            }
        }
        if (!target.isFile || target.length() <= 0L) return null
        if (verifyApk(context, target) != null) {
            // 损坏或版本不符的缓存不复用，删掉避免反复命中
            target.delete()
            return null
        }
        return target
    }

    /**
     * 扫描已下载的更新包，返回版本比当前新且校验通过的最新一个；
     * 顺手清理不比当前新的旧包（更新成功后残留）和损坏包。
     * 无可用缓存返回 null。不做网络请求，可在任意线程调用。
     */
    fun findCachedUpdate(context: Context): CachedUpdate? {
        val current = currentVersionName(context)
        val dir = updatesDir(context)
        // 先把旧缓存目录里的包迁过来一起扫描
        File(context.cacheDir, "updates").listFiles()?.forEach { legacy ->
            if (legacy.isFile && legacy.name.endsWith(".apk")) {
                val dest = File(dir, legacy.name)
                if (!dest.exists()) {
                    try {
                        legacy.copyTo(dest)
                    } catch (_: Exception) {
                        // 迁移失败忽略，下面扫描不到就重新下载
                    }
                }
                legacy.delete()
            }
        }
        var best: CachedUpdate? = null
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            if (file.name.endsWith(".part")) {
                file.delete()
                return@forEach
            }
            val version = file.name
                .removePrefix("AutoClicker-")
                .removeSuffix(".apk")
            if (version == file.name || compareVersions(version, current) <= 0) {
                // 非更新包文件不动；不比当前新的旧包清掉
                if (version != file.name) file.delete()
                return@forEach
            }
            if (file.length() <= 0L || verifyApk(context, file) != null) {
                file.delete()
                return@forEach
            }
            if (best == null || compareVersions(version, best!!.versionName) > 0) {
                best = CachedUpdate(version, file)
            }
        }
        return best
    }

    /** 删除除 [keep] 外的旧更新包，避免目录里堆积多个版本。 */
    private fun pruneOldCachedApks(context: Context, keep: File) {
        updatesDir(context).listFiles()?.forEach { file ->
            if (file.isFile && file.absolutePath != keep.absolutePath &&
                (file.name.endsWith(".apk") || file.name.endsWith(".part"))
            ) {
                file.delete()
            }
        }
    }

    private fun packageInfo(context: Context): PackageInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
    }

    private fun versionCodeOf(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    /**
     * 同步检查更新（内部做网络请求，必须在子线程调用）。
     */
    fun checkForUpdate(context: Context): CheckResult {
        val current = currentVersionName(context)
        val connection = openConnection(LATEST_RELEASE_API)
        try {
            val code = connection.responseCode
            when {
                code == HttpURLConnection.HTTP_NOT_FOUND ->
                    return CheckResult.Failed("仓库还没有发布 Release，暂时无法检查更新")
                code == HttpURLConnection.HTTP_FORBIDDEN ->
                    return CheckResult.Failed("GitHub 接口限流（403），请稍后再试")
                code != HttpURLConnection.HTTP_OK ->
                    return CheckResult.Failed("检查更新失败：服务器返回 $code")
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").trim()
            if (tag.isEmpty()) {
                return CheckResult.Failed("最新 Release 没有版本号 tag，无法比较版本")
            }
            val latestVersion = tag.removePrefix("v").removePrefix("V").trim()
            if (compareVersions(latestVersion, current) <= 0) {
                return CheckResult.UpToDate(tag)
            }
            // 在附件里优先找 .apk，没有再找内含 APK 的 .zip
            // （如直接上传的 Actions artifact）；同类多个时取体积最大的。
            val assets = json.optJSONArray("assets")
            var bestApk: ReleaseInfo? = null
            var bestZip: ReleaseInfo? = null
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name")
                    val isApk = name.endsWith(".apk", ignoreCase = true)
                    val isZip = name.endsWith(".zip", ignoreCase = true)
                    if (!isApk && !isZip) continue
                    val url = asset.optString("browser_download_url")
                    if (url.isEmpty()) continue
                    val size = asset.optLong("size", -1L)
                    val candidate = ReleaseInfo(
                        tagName = tag,
                        versionName = latestVersion,
                        notes = json.optString("body").trim(),
                        assetUrl = url,
                        assetName = name,
                        assetSizeBytes = size,
                        isZipArchive = isZip
                    )
                    if (isApk) {
                        if (bestApk == null || size > bestApk.assetSizeBytes) {
                            bestApk = candidate
                        }
                    } else if (bestZip == null || size > bestZip.assetSizeBytes) {
                        bestZip = candidate
                    }
                }
            }
            val release = bestApk ?: bestZip
                ?: return CheckResult.Failed(
                    "发现新版 $tag，但 Release 里没有 APK 或 zip 附件，无法下载"
                )
            return CheckResult.UpdateAvailable(release)
        } catch (e: Exception) {
            return CheckResult.Failed("检查更新失败：${e.message ?: e.javaClass.simpleName}（请确认网络能访问 GitHub）")
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 同步下载更新包到应用内部目录 filesDir/updates（必须在子线程调用）。
     * 同版本更新包已下载且校验通过时直接复用，不重新下载。
     * 附件是 .apk 时直接保存；是 .zip（如 Actions artifact）时下载后
     * 解压出其中的 .apk。最终都返回可供校验/安装的 APK 文件。
     * onProgress(已下载字节, 总字节)；总字节未知时为 -1。
     * 成功返回文件，失败抛异常（message 可直接展示）。
     */
    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): File {
        cachedApk(context, release.versionName)?.let { return it }
        val dir = updatesDir(context)
        val target = cachedFile(context, release.versionName)
        val assetTemp = File(
            dir,
            "AutoClicker-${release.versionName}." +
                (if (release.isZipArchive) "zip" else "apk") + ".part"
        )
        val apkTemp = File(dir, target.name + ".part")
        assetTemp.delete()
        apkTemp.delete()

        val connection = openConnection(release.assetUrl)
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("下载失败：服务器返回 $code")
            }
            val total = if (connection.contentLengthLong > 0) {
                connection.contentLengthLong
            } else {
                release.assetSizeBytes
            }
            var downloaded = 0L
            connection.inputStream.use { input ->
                FileOutputStream(assetTemp).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, total)
                    }
                    output.flush()
                }
            }
            if (downloaded <= 0L) {
                throw IllegalStateException("下载失败：文件为空")
            }
            if (total > 0 && downloaded < total) {
                throw IllegalStateException("下载不完整（$downloaded/$total 字节），请重试")
            }

            if (release.isZipArchive) {
                extractApkFromZip(assetTemp, apkTemp)
            } else if (!assetTemp.renameTo(apkTemp)) {
                assetTemp.copyTo(apkTemp, overwrite = true)
            }
            if (target.exists()) target.delete()
            if (!apkTemp.renameTo(target)) {
                apkTemp.copyTo(target, overwrite = true)
            }
            pruneOldCachedApks(context, target)
            return target
        } catch (e: Exception) {
            if (e is IllegalStateException) throw e
            throw IllegalStateException("下载失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            connection.disconnect()
            assetTemp.delete()
            apkTemp.delete()
        }
    }

    /**
     * 从 zip 中解压 APK 到 [output]：优先取名为 app-debug.apk 的条目
     * （Actions artifact 的固定产物名），否则取体积最大的 .apk 条目。
     * 输出文件名由调用方固定，不使用条目路径，避免 zip 路径穿越；
     * 解压大小设上限，防止异常压缩包撑爆缓存。
     */
    private fun extractApkFromZip(zip: File, output: File) {
        val maxApkBytes = 200L * 1024 * 1024
        try {
            ZipFile(zip).use { zipFile ->
                val apkEntries = zipFile.entries().toList().filter { entry ->
                    !entry.isDirectory &&
                        entry.name.endsWith(".apk", ignoreCase = true)
                }
                val entry = apkEntries.firstOrNull {
                    it.name.substringAfterLast('/').equals("app-debug.apk", ignoreCase = true)
                } ?: apkEntries.maxByOrNull { it.size }
                    ?: throw IllegalStateException("下载的 zip 里没有 APK 文件，无法更新")
                if (entry.size > maxApkBytes) {
                    throw IllegalStateException("zip 里的 APK 过大，已取消更新")
                }
                var extracted = 0L
                zipFile.getInputStream(entry).use { input ->
                    FileOutputStream(output).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            extracted += read
                            if (extracted > maxApkBytes) {
                                throw IllegalStateException("zip 里的 APK 过大，已取消更新")
                            }
                            out.write(buffer, 0, read)
                        }
                        out.flush()
                    }
                }
                if (extracted <= 0L) {
                    throw IllegalStateException("zip 里的 APK 为空，无法更新")
                }
            }
        } catch (e: IllegalStateException) {
            output.delete()
            throw e
        } catch (e: Exception) {
            output.delete()
            throw IllegalStateException(
                "解压更新包失败：${e.message ?: e.javaClass.simpleName}，请重试"
            )
        }
    }

    /**
     * 校验下载的 APK：包名必须与本应用一致，版本必须比当前新。
     * 返回 null 表示通过，否则返回可直接展示的错误说明。
     */
    fun verifyApk(context: Context, apk: File): String? {
        val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                apk.absolutePath,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        } ?: return "下载的 APK 无法解析，可能已损坏，请重新下载"
        if (archiveInfo.packageName != context.packageName) {
            return "下载的 APK 包名不符（${archiveInfo.packageName}），已取消安装"
        }
        val currentCode = try {
            versionCodeOf(packageInfo(context))
        } catch (_: Exception) {
            -1L
        }
        if (currentCode >= 0 && versionCodeOf(archiveInfo) <= currentCode) {
            return "下载的 APK 版本不比当前新，已取消安装"
        }
        return null
    }

    /**
     * 比对下载 APK 与已安装版本的签名证书。
     * true 同签名可覆盖安装；false 签名不一致（系统必拒覆盖安装，
     * 需卸载旧版后重装）；null 取不到签名信息，交给系统安装时判断。
     */
    fun hasSameSignature(context: Context, apk: File): Boolean? {
        return try {
            val installed = signingCertificates(context, null)
            val archive = signingCertificates(context, apk)
            if (installed.isEmpty() || archive.isEmpty()) {
                null
            } else {
                installed == archive
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 取签名证书的字节集合；[apk] 为 null 时取已安装版本。 */
    private fun signingCertificates(context: Context, apk: File?): Set<String> {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val info = if (apk == null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(flags.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, flags)
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    apk.absolutePath,
                    PackageManager.PackageInfoFlags.of(flags.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags)
            }
        } ?: return emptySet()
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        } ?: return emptySet()
        return signatures.map { it.toCharsString() }.toSet()
    }

    /**
     * 把已下载的更新包另存到系统「下载」文件夹，返回展示名（如
     * 「下载/AutoClicker-v1.6.3.apk」）；失败返回 null。
     * 签名不一致需卸载旧版时，卸载会删掉应用目录里的更新包，
     * 先另存一份，卸载后可直接从下载文件夹安装新版、不用重下。
     * Android 10+ 走 MediaStore 无需存储权限；更低版本返回 null，
     * 由界面提示卸载后重新下载。同步文件 IO，子线程调用。
     */
    fun exportApkToDownloads(context: Context, apk: File, versionName: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val displayName = "AutoClicker-v$versionName.apk"
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(
                    MediaStore.Downloads.MIME_TYPE,
                    "application/vnd.android.package-archive"
                )
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: return null
            val copied = try {
                context.contentResolver.openOutputStream(uri)?.use { output ->
                    apk.inputStream().use { input -> input.copyTo(output) }
                } != null
            } catch (_: Exception) {
                false
            }
            if (!copied) {
                try {
                    context.contentResolver.delete(uri, null, null)
                } catch (_: Exception) {
                    // 忽略清理失败
                }
                return null
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            context.contentResolver.update(uri, values, null, null)
            "下载/$displayName"
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 通过 PackageInstaller 会话安装 APK。提交后系统会经
     * [InstallResultReceiver] 回调，需要用户确认时由接收器拉起系统安装界面。
     * 返回 null 表示会话已提交，否则返回错误说明。
     */
    fun installApk(context: Context, apk: File): String? {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        )
        params.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // 明确要求用户确认安装，避免静默安装被系统拒绝
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        var session: PackageInstaller.Session? = null
        return try {
            val sessionId = installer.createSession(params)
            session = installer.openSession(sessionId)
            session.openWrite("update.apk", 0, apk.length()).use { output ->
                apk.inputStream().use { input -> input.copyTo(output) }
                session.fsync(output)
            }
            val intent = Intent(context, InstallResultReceiver::class.java).apply {
                action = InstallResultReceiver.ACTION_INSTALL_RESULT
            }
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // 系统要往 Intent 里填安装状态，必须可变
                flags = flags or PendingIntent.FLAG_MUTABLE
            }
            val pendingIntent = PendingIntent.getBroadcast(context, sessionId, intent, flags)
            session.commit(pendingIntent.intentSender)
            null
        } catch (e: Exception) {
            try {
                session?.abandon()
            } catch (_: Exception) {
                // 忽略放弃会话时的二次异常
            }
            "发起安装失败：${e.message ?: e.javaClass.simpleName}"
        } finally {
            try {
                session?.close()
            } catch (_: Exception) {
                // 忽略关闭异常
            }
        }
    }

    private fun openConnection(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", "AutoClicker-Android")
        return connection
    }

    /** 比较形如 1.6.1 / 1.7 的版本号；a>b 返回正数，相等 0，a<b 负数。非数字段按 0 处理。 */
    fun compareVersions(a: String, b: String): Int {
        val partsA = a.split(".")
        val partsB = b.split(".")
        val length = maxOf(partsA.size, partsB.size)
        for (i in 0 until length) {
            val numA = partsA.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            val numB = partsB.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            if (numA != numB) return numA.compareTo(numB)
        }
        return 0
    }
}
