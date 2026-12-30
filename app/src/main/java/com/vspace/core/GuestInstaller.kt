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

    /** Chép APK từ File cục bộ (dùng cho nhân bản app đã cài hoặc vừa tải về). */
    fun installFile(ctx: Context, src: File): Pair<String, String> {
        if (!src.exists() || src.length() == 0L) error("File APK không tồn tại hoặc rỗng")
        val info = ctx.packageManager.getPackageArchiveInfo(src.path, PackageManager.GET_ACTIVITIES)
            ?: error("Không đọc được APK (có thể bị hỏng hoặc là split APK cần gộp trước)")
        val pkg = info.packageName
        val dir = File(ctx.dataDir, "virtual/apps/$pkg").apply { mkdirs() }
        val apk = File(dir, "base.apk")
        if (apk.exists()) apk.setWritable(true)
        src.copyTo(apk, overwrite = true)
        apk.setReadOnly() // Android 14+: DexClassLoader từ file ghi được sẽ bị chặn
        extractLibs(apk, File(dir, "lib"))
        return pkg to apk.path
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
                    z.getInputStream(e).use { i -> f.outputStream().use { i.copyTo(it) } }
                }
        }
    }
}
