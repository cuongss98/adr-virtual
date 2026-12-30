package com.vspace.core

import android.content.Context
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.util.zip.ZipFile

object GuestInstaller {
    /** Chép APK vào virtual/apps/<pkg>/base.apk và giải nén .so của ABI máy vào lib/. Trả về (pkg, đường dẫn). */
    fun install(ctx: Context, src: Uri): Pair<String, String> {
        val tmp = File(ctx.cacheDir, "incoming.apk")
        ctx.contentResolver.openInputStream(src)!!.use { i -> tmp.outputStream().use { i.copyTo(it) } }
        val info = ctx.packageManager.getPackageArchiveInfo(tmp.path, PackageManager.GET_ACTIVITIES)
            ?: error("Không đọc được APK (split APK cần gộp trước)")
        val pkg = info.packageName
        val dir = File(ctx.dataDir, "virtual/apps/$pkg").apply { mkdirs() }
        val apk = File(dir, "base.apk")
        tmp.copyTo(apk, overwrite = true); tmp.delete()
        apk.setReadOnly() // Android 14+: DexClassLoader từ file ghi được sẽ bị chặn
        extractLibs(apk, File(dir, "lib"))
        return pkg to apk.path
    }

    private fun extractLibs(apk: File, out: File) {
        out.mkdirs()
        val abi = Build.SUPPORTED_ABIS.first { abi -> ZipFile(apk).use { z -> z.entries().asSequence().any { it.name.startsWith("lib/$abi/") } } }
        ZipFile(apk).use { z ->
            z.entries().asSequence().filter { it.name.startsWith("lib/$abi/") && it.name.endsWith(".so") }.forEach { e ->
                val f = File(out, e.name.substringAfterLast('/'))
                z.getInputStream(e).use { i -> f.outputStream().use { i.copyTo(it) } }
            }
        }
    }
}
