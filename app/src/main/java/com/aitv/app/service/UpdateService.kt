package com.aitv.app.service

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.serialization.json.Json
import okhttp3.Request
import com.aitv.app.model.GithubRelease
import com.aitv.app.model.UpdateInfo
import java.io.File

/**
 * 应用更新服务。阻塞方法，必须在 Dispatchers.IO 调用；失败抛 ApiException。
 * 复用 MediaHttp.httpClient（trust-all），与项目网络约定一致。
 */
object UpdateService {
    private const val TAG = "UpdateService"
    internal const val LATEST_URL =
        "https://api.github.com/repos/xujingfire/Selene-TV-source/releases/latest"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 下载专用客户端：APK 较大，放宽 readTimeout 防止慢速/卡顿网络中途超时。 */
    private val downloadClient by lazy {
        MediaHttp.httpClient.newBuilder()
            .readTimeout(5, java.util.concurrent.TimeUnit.MINUTES)
            .build()
    }

    /** 当前 versionName（与 SettingsTab.VersionColophon 一致，不依赖 BuildConfig）。 */
    fun currentVersionName(context: Context): String =
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: ""

    /**
     * 检查更新。返回 UpdateInfo，或 null（无更新 / CI 构建中无资产 / 无匹配架构）。
     * 网络或解析失败抛 ApiException。
     */
    fun checkForUpdate(context: Context): UpdateInfo? {
        val release = fetchLatestRelease()
        val current = currentVersionName(context)
        val abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList()
        return UpdateLogic.buildUpdateInfo(release, current, abis)
    }

    private fun fetchLatestRelease(): GithubRelease {
        val proxyBase = AppDataService.getGithubProxyUrlSync()
        val candidates = UpdateLogic.buildUrlCandidates(LATEST_URL, proxyBase)
        var lastError: ApiException? = null
        for ((idx, url) in candidates.withIndex()) {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "AiTV")
                .build()
            try {
                MediaHttp.httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw ApiException("检查更新失败 (${resp.code})", resp.code)
                    }
                    val body = resp.body?.string() ?: throw ApiException("检查更新失败：空响应")
                    return json.decodeFromString<GithubRelease>(body)
                }
            } catch (e: ApiException) {
                lastError = e
                if (idx < candidates.lastIndex) {
                    runCatching { Log.w(TAG, "fetchLatestRelease via mirror failed, fallback to direct: ${e.message}") }
                }
            } catch (e: Exception) {
                lastError = ApiException("检查更新失败：${e.message}")
                runCatching { Log.w(TAG, "fetchLatestRelease failed ($url): ${e.message}") }
            }
        }
        throw lastError ?: ApiException("检查更新失败")
    }

    /**
     * 下载 APK 到 cacheDir/update/。下载前清空该目录。
     * 若配置了 GitHub 加速地址，优先走加速下载并校验 APK 魔数与体积；失败自动回退官方直连。
     * onProgress 回调 0f..1f；总长未知时回调 -1f。失败抛 ApiException 并删除残文件。
     */
    fun downloadApk(context: Context, info: UpdateInfo, onProgress: (Float) -> Unit): File {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val outFile = File(dir, "AiTV-${info.version}-${info.abi}.apk")
        val proxyBase = AppDataService.getGithubProxyUrlSync()
        val candidates = UpdateLogic.buildUrlCandidates(info.apkUrl, proxyBase)

        var lastError: ApiException? = null
        for ((idx, url) in candidates.withIndex()) {
            outFile.delete()
            val request = Request.Builder().url(url).header("User-Agent", "AiTV").build()
            try {
                downloadClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) throw ApiException("下载失败 (${resp.code})", resp.code)
                    val contentType = resp.header("Content-Type").orEmpty()
                    if (contentType.startsWith("text/html", ignoreCase = true)) {
                        throw ApiException("下载失败：加速节点返回网页而非安装包")
                    }
                    val body = resp.body ?: throw ApiException("下载失败：空响应")
                    val total = body.contentLength().takeIf { it > 0 } ?: info.apkSize
                    body.byteStream().use { input ->
                        outFile.outputStream().use { output ->
                            val buf = ByteArray(8 * 1024)
                            var downloaded = 0L
                            var headerChecked = false
                            val headerBuf = ByteArray(4)
                            var headerFill = 0
                            var read = input.read(buf)
                            while (read != -1) {
                                if (!headerChecked) {
                                    val copy = minOf(read, 4 - headerFill)
                                    System.arraycopy(buf, 0, headerBuf, headerFill, copy)
                                    headerFill += copy
                                    if (headerFill == 4) {
                                        if (!UpdateLogic.isValidApkHeader(headerBuf, 4)) {
                                            throw ApiException("下载失败：文件格式异常")
                                        }
                                        headerChecked = true
                                    }
                                }
                                output.write(buf, 0, read)
                                downloaded += read
                                onProgress(if (total > 0) (downloaded.toFloat() / total).coerceAtMost(1f) else -1f)
                                read = input.read(buf)
                            }
                            if (!headerChecked || downloaded <= 0L) {
                                throw ApiException("下载失败：安装包为空")
                            }
                            if (info.apkSize > 0L && downloaded != info.apkSize) {
                                throw ApiException("下载不完整 ($downloaded/${info.apkSize})")
                            }
                        }
                    }
                }
                return outFile
            } catch (e: ApiException) {
                outFile.delete()
                lastError = e
                if (idx < candidates.lastIndex) {
                    onProgress(0f)
                    runCatching { Log.w(TAG, "downloadApk via mirror failed, fallback to direct: ${e.message}") }
                }
            } catch (e: Exception) {
                outFile.delete()
                lastError = ApiException("下载失败：${e.message}")
                runCatching { Log.w(TAG, "downloadApk failed ($url): ${e.message}") }
                if (idx < candidates.lastIndex) {
                    onProgress(0f)
                }
            }
        }
        throw lastError ?: ApiException("下载失败")
    }
}
