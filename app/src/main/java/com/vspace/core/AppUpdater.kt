package com.vspace.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class CommitInfo(
    val shortSha: String,
    val message: String,
    val date: String
)

object AppUpdater {
    const val REPO_OWNER = "cuongss98"
    const val REPO_NAME = "adr-virtual"
    const val BRANCH = "main"
    const val APK_URL = "https://raw.githubusercontent.com/$REPO_OWNER/$REPO_NAME/$BRANCH/dist/virtualspace-debug.apk"
    private const val COMMIT_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/commits/$BRANCH"

    fun fetchLatestCommit(): CommitInfo {
        val conn = (URL(COMMIT_API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "VirtualSpace/1.0")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("GitHub API trả HTTP $code")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val sha = json.optString("sha").take(7)
            val commit = json.optJSONObject("commit")
            val msg = commit?.optString("message")?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            val date = commit?.optJSONObject("author")?.optString("date").orEmpty()
            return CommitInfo(sha, msg, date)
        } finally {
            conn.disconnect()
        }
    }

    fun downloadUpdateApk(
        ctx: Context,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        val downloaded = AppDownloader.downloadApk(ctx, APK_URL, onProgress)
        val out = File(ctx.cacheDir, "virtualspace-update.apk")
        if (out.exists()) out.delete()
        downloaded.copyTo(out, overwrite = true)
        downloaded.delete()
        return out
    }

    /** Mở trình cài đặt hệ thống cho file APK vừa tải; trả về false nếu chưa được cấp quyền cài nguồn ngoài. */
    fun launchInstaller(ctx: Context, apkFile: File): Boolean {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${ctx.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(permIntent)
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(installIntent)
        return true
    }
}
