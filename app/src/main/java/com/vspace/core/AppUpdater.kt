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
    private const val APK_PATH = "dist/virtualspace-debug.apk"
    const val APK_URL = "https://raw.githubusercontent.com/$REPO_OWNER/$REPO_NAME/$BRANCH/$APK_PATH"
    private const val CONTENTS_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/contents/$APK_PATH?ref=$BRANCH"
    private const val COMMIT_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/commits/$BRANCH"
    private const val PREFS = "vspace_updater"
    private const val KEY_TOKEN = "github_token"

    fun getToken(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, "").orEmpty().trim()

    fun saveToken(ctx: Context, token: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TOKEN, token.trim())
            .apply()
    }

    fun fetchLatestCommit(ctx: Context): CommitInfo {
        val token = getToken(ctx)
        val conn = (URL(COMMIT_API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "VirtualSpace/1.0")
            if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
        }
        try {
            val code = conn.responseCode
            if (code == 404) {
                error("HTTP 404: Repo đang Private hoặc sai nhánh. Chuyển repo sang Public hoặc nhập GitHub Token (read-only) rồi thử lại.")
            }
            if (code == 401 || code == 403) {
                error("HTTP $code: GitHub Token không hợp lệ hoặc thiếu quyền đọc repo.")
            }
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
        val token = getToken(ctx)
        val url = if (token.isNotEmpty()) URL(CONTENTS_API) else URL(APK_URL)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "VirtualSpace/1.0")
            if (token.isNotEmpty()) {
                setRequestProperty("Accept", "application/vnd.github.raw")
                setRequestProperty("Authorization", "Bearer $token")
            }
        }
        try {
            val code = conn.responseCode
            if (code == 404) {
                error("HTTP 404 khi tải APK: Repo đang Private hoặc thiếu file $APK_PATH.")
            }
            if (code !in 200..299) error("Tải APK thất bại (HTTP $code)")
            val total = conn.contentLengthLong
            val out = File(ctx.cacheDir, "virtualspace-update.apk")
            if (out.exists()) out.delete()
            conn.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    var downloaded = 0L
                    var read: Int
                    var lastEmit = 0L
                    while (input.read(buf).also { read = it } != -1) {
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 80L || downloaded == total) {
                            onProgress(downloaded, total)
                            lastEmit = now
                        }
                    }
                    onProgress(downloaded, total)
                }
            }
            return out
        } finally {
            conn.disconnect()
        }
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
