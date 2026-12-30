package com.vspace.core

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import android.webkit.WebView
import com.vspace.native.IORedirect
import com.vspace.spoof.DeviceProfile
import com.vspace.spoof.DeviceProfileSpoofer
import com.vspace.vams.VAMS
import com.vspace.vams.VPackageManager

/**
 * Application của Host. Chạy ở mọi process:
 *  - process chính: chỉ khởi tạo registry/VAMS (phía UI)
 *  - process :pN: nạp instance của slot N, cài toàn bộ hook TRƯỚC khi code Guest chạy.
 */
class VirtualCore : Application() {
    companion object {
        lateinit var registry: InstanceRegistry
        const val TAG = "VirtualCore"

        @Volatile
        var lastInitLog: String = ""
            private set

        fun appendLog(msg: String) {
            lastInitLog = if (lastInitLog.isEmpty()) msg else "$lastInitLog\n$msg"
        }

        fun crashFile(ctx: Context): java.io.File =
            java.io.File(ctx.dataDir, "virtual/last_crash.txt")

        fun recordCrash(ctx: Context, tag: String, t: Throwable) {
            try {
                val f = crashFile(ctx)
                f.parentFile?.mkdirs()
                var root: Throwable = t
                while (root.cause != null && root.cause !== root) {
                    root = root.cause!!
                }
                val body = buildString {
                    appendLine("=== CRASH: $tag (${android.app.Application.getProcessName()} / slot p${com.vspace.vams.VAMS.slot}) ===")
                    if (root !== t) {
                        appendLine("=== ROOT CAUSE ===")
                        appendLine(Log.getStackTraceString(root))
                    }
                    appendLine("=== FULL STACK ===")
                    appendLine(Log.getStackTraceString(t))
                    appendLine("--- Init log ---")
                    appendLine(lastInitLog)
                }
                f.writeText(body)
            } catch (_: Throwable) {}
        }
        fun isIgnorableGmsPackageError(t: Throwable): Boolean {
            var cur: Throwable? = t
            while (cur != null) {
                val msg = cur.message.orEmpty()
                val isSecPkg = cur is SecurityException &&
                    (msg.contains("Unknown calling package name", ignoreCase = true) ||
                        msg.contains("does not belong to", ignoreCase = true))
                if (isSecPkg) {
                    val stack = Log.getStackTraceString(t)
                    if (stack.contains("com.google.android.gms") ||
                        stack.contains("measurementdynamite") ||
                        stack.contains("firebase")
                    ) {
                        return true
                    }
                }
                cur = if (cur.cause !== cur) cur.cause else null
            }
            return false
        }
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        registry = InstanceRegistry(base)
        VAMS.initHost(base)
        registry.all().forEach { VAMS.register(VAMS.Guest(it.pkg, it.apkPath, it.userId)) }

        val proc = Application.getProcessName()
        val slot = Regex(":p(\\d+)$").find(proc)?.groupValues?.get(1)?.toIntOrNull() ?: return
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (isIgnorableGmsPackageError(throwable)) {
                Log.w(TAG, "[GMS-BG] Ignored non-fatal calling package error: ${throwable.message}")
                appendLog("[GMS-BG] Ignored: ${throwable.message}")
                return@setDefaultUncaughtExceptionHandler
            }
            recordCrash(base, "Uncaught[${thread.name}]", throwable)
            prevHandler?.uncaughtException(thread, throwable)
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            while (true) {
                try {
                    android.os.Looper.loop()
                } catch (t: Throwable) {
                    if (isIgnorableGmsPackageError(t)) {
                        Log.w(TAG, "[GMS-Main] Ignored non-fatal calling package error: ${t.message}")
                        appendLog("[GMS-Main] Ignored: ${t.message}")
                    } else {
                        recordCrash(base, "MainLooper", t)
                        throw t
                    }
                }
            }
        }
        val inst = registry.get(slot)
        if (inst == null) {
            appendLog("Không tìm thấy cấu hình instance cho slot p$slot")
            return
        }

        // Cô lập từng bước try/catch để lỗi 1 hook phụ không chặn VAMS!
        // 1) Activity stub & Instrumentation (bắt buộc chạy trước tiên)
        runStep("VAMS.install") { VAMS.install(base, slot) }
        runStep("VAMS.hookInstrumentation") { VAMS.hookInstrumentation() }
        runStep("VPackageManager.install") { VPackageManager.install(base) }
        runStep("VBinderFixer") {
            com.vspace.vams.VBinderFixer.hookSystemServices(packageName)
            com.vspace.vams.VBinderFixer.hookSettingsProviders(base, packageName)
            com.vspace.vams.VBinderFixer.fixMtkResources(base.resources, packageName)
        }

        // 2) WebView cô lập (phải trước khi tạo WebView đầu tiên)
        runStep("WebView.suffix") {
            if (Build.VERSION.SDK_INT >= 28) {
                WebView.setDataDirectorySuffix("vs_${inst.userId}_${inst.pkg}")
            }
        }

        // 3) IO redirect (C/C++ ShadowHook)
        runStep("IORedirect") {
            check(IORedirect.install(packageName, inst.pkg, inst.userId)) { "IORedirect.nativeInstall trả false" }
        }

        // 4) Device spoofing (truyền base trực tiếp, không dùng currentApplication())
        runStep("DeviceProfileSpoofer") {
            DeviceProfileSpoofer.apply(
                base,
                DeviceProfile(
                    inst.androidId, inst.model, inst.manufacturer, inst.manufacturer,
                    inst.serial, inst.gaid, "Viettel", "45204", "vn"
                )
            )
        }
    }

    private inline fun runStep(name: String, block: () -> Unit) {
        try {
            block()
            appendLog("[OK] $name")
        } catch (t: Throwable) {
            val line = "[ERR] $name: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, line, t)
            appendLog(line)
        }
    }
}
