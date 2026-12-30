package com.vspace.core

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import java.io.File
import java.util.zip.ZipFile

object GuestInstaller {
    /** Chép APK từ Uri vào virtual/apps/<pkg>/base.apk và giải nén .so. */
    fun install(ctx: Context, src: Uri): Pair<String, String> {
        val tmp = File(ctx.cacheDir, "incoming.apk")
        ctx.contentResolver.openInputStream(src)!!.use { i -> tmp.outputStream().use { i.copyTo(it) } }
        return try {
            installFile(ctx, tmp)
        } finally {
            tmp.delete()
        }
    }

    /** Chép APK từ File cục bộ (dùng cho tải về hoặc chọn file APK đơn). */
    fun installFile(ctx: Context, src: File): Pair<String, String> =
        installInstalledApp(ctx, src.path, null)

    /**
     * Cài đặt đầy đủ cả base.apk và toàn bộ split APKs (config ABI, density, ngôn ngữ...).
     * Giải nén toàn bộ thư viện native (.so) từ base + splits vào lib/.
     */
    fun installInstalledApp(
        ctx: Context,
        sourceDir: String,
        splitSourceDirs: Array<String>?
    ): Pair<String, String> {
        val src = File(sourceDir)
        if (!src.exists() || src.length() == 0L) error("File APK không tồn tại hoặc rỗng")
        val info = ctx.packageManager.getPackageArchiveInfo(src.path, PackageManager.GET_ACTIVITIES)
            ?: error("Không đọc được APK (có thể bị hỏng)")
        val pkg = info.packageName
        val appDir = File(ctx.dataDir, "virtual/apps/$pkg").apply { mkdirs() }
        val libDir = File(appDir, "lib").apply { mkdirs() }
        val splitsDir = File(appDir, "splits")

        // Dọn splits cũ
        if (splitsDir.exists()) {
            splitsDir.listFiles()?.forEach { it.setWritable(true); it.delete() }
        }

        // Chép base.apk
        val baseApk = File(appDir, "base.apk")
        if (baseApk.exists()) baseApk.setWritable(true)
        src.copyTo(baseApk, overwrite = true)
        baseApk.setReadOnly() // Android 14+: DexClassLoader từ file ghi được sẽ bị chặn
        extractLibs(baseApk, libDir)

        // Chép toàn bộ split APKs nếu có
        if (!splitSourceDirs.isNullOrEmpty()) {
            splitsDir.mkdirs()
            splitSourceDirs.forEach { splitPath ->
                val splitSrc = File(splitPath)
                if (splitSrc.exists() && splitSrc.length() > 0L) {
                    val splitDst = File(splitsDir, splitSrc.name)
                    if (splitDst.exists()) splitDst.setWritable(true)
                    splitSrc.copyTo(splitDst, overwrite = true)
                    splitDst.setReadOnly()
                    extractLibs(splitDst, libDir)
                }
            }
        }

        return pkg to baseApk.path
    }

    /** Trả về danh sách split APKs đã chép của app khách. */
    fun splitPathsFor(baseApkPath: String): Array<String>? {
        val splitsDir = File(File(baseApkPath).parentFile, "splits")
        if (!splitsDir.exists()) return null
        val files = splitsDir.listFiles { f -> f.isFile && f.name.endsWith(".apk") }
            ?.sortedBy { it.name }
            ?.map { it.path }
            ?.toTypedArray()
        return if (files.isNullOrEmpty()) null else files
    }

    private fun extractLibs(apk: File, out: File) {
        out.mkdirs()
        ZipFile(apk).use { z ->
            val abi = Build.SUPPORTED_ABIS.firstOrNull { candidate ->
                z.entries().asSequence().any { it.name.startsWith("lib/$candidate/") }
            } ?: return
            z.entries().asSequence()
                .filter { it.name.startsWith("lib/$abi/") && it.name.endsWith(".so") }
                .forEach { e ->
                    val f = File(out, e.name.substringAfterLast('/'))
                    if (f.exists()) f.setWritable(true)
                    z.getInputStream(e).use { i -> f.outputStream().use { i.copyTo(it) } }
                }
        }
    }
}
