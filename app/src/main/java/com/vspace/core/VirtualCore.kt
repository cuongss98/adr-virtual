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

/**
 * Application của Host. Chạy ở mọi process:
 *  - process chính: chỉ khởi tạo registry/VAMS (phía UI)
 *  - process :pN: nạp instance của slot N, cài toàn bộ hook TRƯỚC khi code Guest chạy.
 */
class VirtualCore : Application() {
    companion object {
        lateinit var registry: InstanceRegistry
        const val TAG = "VirtualCore"
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        registry = InstanceRegistry(base)
        VAMS.initHost(base)
        registry.all().forEach { VAMS.register(VAMS.Guest(it.pkg, it.apkPath, it.userId)) }

        val proc = Application.getProcessName()
        val slot = Regex(":p(\\d+)$").find(proc)?.groupValues?.get(1)?.toIntOrNull() ?: return
        val inst = registry.get(slot) ?: return

        try {
            // 1) WebView cô lập (phải trước khi tạo WebView đầu tiên)
            if (Build.VERSION.SDK_INT >= 28) WebView.setDataDirectorySuffix("vs_${inst.userId}_${inst.pkg}")
            // 2) IO redirect
            check(IORedirect.install(packageName, inst.pkg, inst.userId)) { "IORedirect failed" }
            // 3) Device spoofing
            DeviceProfileSpoofer.apply(DeviceProfile(
                inst.androidId, inst.model, inst.manufacturer, inst.manufacturer, inst.serial, inst.gaid,
                "Viettel", "45204", "vn"))
            // 4) Activity stub
            VAMS.install(base, slot)
            VAMS.hookInstrumentation()
            com.vspace.vams.VPackageManager.install(base)
        } catch (t: Throwable) {
            Log.e(TAG, "init slot $slot failed", t)
        }
    }
}

