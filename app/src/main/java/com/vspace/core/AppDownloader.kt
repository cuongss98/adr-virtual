package com.vspace.core

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class InstalledApp(
    val label: String,
    val pkg: String,
    val sourceDir: String,
    val splitSourceDirs: Array<String>?
) {
    val hasSplits: Boolean get() = !splitSourceDirs.isNullOrEmpty()
}

object AppDownloader {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    /** Tải APK từ URL trực tiếp, báo tiến độ (0f..1f hoặc -1f nếu không rõ dung lượng). */
    fun downloadApk(
        ctx: Context,
        urlString: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        val url = URL(urlString.trim())
        if (url.protocol != "http" && url.protocol != "https") {
            error("Chỉ hỗ trợ liên kết http:// hoặc https://")
        }
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "VirtualSpace/1.0")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                error("Tải thất bại (HTTP $code)")
            }
            val total = conn.contentLengthLong
            val outFile = File(ctx.cacheDir, "downloaded.apk")
            if (outFile.exists()) outFile.delete()

            conn.inputStream.use { input ->
                outFile.outputStream().use { output ->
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
            return outFile
        } finally {
            conn.disconnect()
        }
    }

    /** Lấy URL tải APK mới nhất từ F-Droid API công khai theo Package ID. */
    fun resolveFDroidApkUrl(packageId: String): String {
        val pkg = packageId.trim()
        if (pkg.isEmpty() || !pkg.contains('.')) {
            error("Package ID không hợp lệ (ví dụ: org.fdroid.fdroid)")
        }
        val apiUrl = URL("https://f-droid.org/api/v1/packages/$pkg")
        val conn = (apiUrl.openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", "VirtualSpace/1.0")
        }
        try {
            val code = conn.responseCode
            if (code == 404) error("Không tìm thấy $pkg trên F-Droid")
            if (code !in 200..299) error("Lỗi F-Droid API (HTTP $code)")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val versionCode = json.optLong("suggestedVersionCode", -1L)
            if (versionCode <= 0L) error("Không có phiên bản khả dụng cho $pkg")
            return "https://f-droid.org/repo/${pkg}_${versionCode}.apk"
        } finally {
            conn.disconnect()
        }
    }

    /** Liệt kê các ứng dụng người dùng đã cài trên máy thật để nhân bản trực tiếp. */
    fun listInstalledApps(ctx: Context): List<InstalledApp> {
        val pm = ctx.packageManager
        val self = ctx.packageName
        return pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .asSequence()
            .filter { ai ->
                ai.packageName != self &&
                    (ai.flags and ApplicationInfo.FLAG_SYSTEM) == 0 &&
                    pm.getLaunchIntentForPackage(ai.packageName) != null
            }
            .map { ai ->
                InstalledApp(
                    label = pm.getApplicationLabel(ai).toString(),
                    pkg = ai.packageName,
                    sourceDir = ai.sourceDir,
                    splitSourceDirs = ai.splitSourceDirs
                )
            }
            .sortedBy { it.label.lowercase() }
            .toList()
    }
}
