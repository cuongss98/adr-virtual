package com.vspace.vams

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Process
import android.util.Log
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Proxy IPackageManager: app khách thấy đúng packageName, versionName, quyền khai báo, chữ ký APK của chính nó.
 * Lưu ý: quyền runtime thật vẫn do Android cấp theo Host (cùng UID) -> Host Manifest phải khai báo
 * các permission mà app khách cần (CAMERA, RECORD_AUDIO, READ_MEDIA_*...).
 */
object VPackageManager {
    private const val TAG = "VPM"
    private const val FLAGS = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
        PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS or PackageManager.GET_PERMISSIONS or
        PackageManager.GET_META_DATA or PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_CONFIGURATIONS
    private val cache = HashMap<String, PackageInfo>()
    private lateinit var host: Context

    fun install(ctx: Context) {
        host = ctx
        try {
            val atCls = Class.forName("android.app.ActivityThread")
            // 1) ActivityThread.sPackageManager
            val sPm = atCls.getDeclaredField("sPackageManager").apply { isAccessible = true }
            val real = sPm.get(null) ?: atCls.getMethod("getPackageManager").invoke(null)
            val iface = Class.forName("android.content.pm.IPackageManager")
            val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), Handler(real))
            sPm.set(null, proxy)
            // 2) ApplicationPackageManager.mPM của Context Host (Context của Guest tạo sau sẽ lấy sPackageManager)
            val pm = ctx.packageManager
            pm.javaClass.getDeclaredField("mPM").apply { isAccessible = true }.set(pm, proxy)
        } catch (t: Throwable) {
            Log.e(TAG, "hook IPackageManager failed", t)
        }
    }

    private fun guestInfo(pkg: String): PackageInfo? {
        val g = VAMS.guestOf(pkg) ?: return null
        return cache.getOrPut(pkg) {
            val pi = host.packageManager.getPackageArchiveInfo(g.apkPath, FLAGS) ?: return null
            fix(pi, g)
            pi
        }
    }

    private fun fix(pi: PackageInfo, g: VAMS.Guest) {
        val ai = pi.applicationInfo ?: return
        ai.sourceDir = g.apkPath; ai.publicSourceDir = g.apkPath
        val splits = com.vspace.core.GuestInstaller.splitPathsFor(g.apkPath)
        ai.splitSourceDirs = splits
        ai.splitPublicSourceDirs = splits
        ai.nativeLibraryDir = File(g.apkPath).parent + "/lib"
        ai.dataDir = "${host.applicationInfo.dataDir}/virtual/user_${g.userId}/${g.pkg}"
        ai.uid = Process.myUid()
        ai.processName = ai.processName ?: g.pkg
        // GET_SIGNING_CERTIFICATES từ archive: signingInfo có sẵn (API 28+). Gán lại signatures cũ cho app đọc cách cũ.
        pi.signatures = pi.signingInfo?.apkContentsSigners
        pi.activities?.forEach { it.applicationInfo = ai }
        pi.services?.forEach { it.applicationInfo = ai }
        pi.receivers?.forEach { it.applicationInfo = ai }
        pi.providers?.forEach { it.applicationInfo = ai }
    }

    private class Handler(val real: Any?) : InvocationHandler {
        override fun invoke(proxy: Any, m: Method, args: Array<out Any?>?): Any? {
            val a = args ?: emptyArray()
            val name = a.firstOrNull() as? String
            try {
                when (m.name) {
                    "getPackageInfo", "getPackageInfoVersioned" -> if (name != null) guestInfo(name)?.let { return it }
                    "getApplicationInfo" -> if (name != null) guestInfo(name)?.let { return it.applicationInfo }
                    "getInstallerPackageName" -> if (name != null && VAMS.guestOf(name) != null) return "com.android.vending"
                    "getPackageUid" -> if (name != null && VAMS.guestOf(name) != null) return Process.myUid()
                    "getActivityInfo", "getServiceInfo", "getReceiverInfo", "getProviderInfo" -> {
                        val cn = a.firstOrNull() as? android.content.ComponentName
                        if (cn != null) guestInfo(cn.packageName)?.let { pi ->
                            val list = when (m.name) {
                                "getActivityInfo" -> pi.activities?.asList()
                                "getServiceInfo" -> pi.services?.asList()
                                "getReceiverInfo" -> pi.receivers?.asList()
                                else -> pi.providers?.asList()
                            }
                            list?.firstOrNull { it.name == cn.className }?.let { return it }
                        }
                    }
                    "checkSignatures" -> { // so sánh chữ ký giữa 2 package guest <-> guest/host
                        val n2 = a.getOrNull(1) as? String
                        if (name != null && n2 != null && (VAMS.guestOf(name) != null || VAMS.guestOf(n2) != null)) {
                            val s1 = guestInfo(name)?.signatures?.map { it.toCharsString() }
                            val s2 = guestInfo(n2)?.signatures?.map { it.toCharsString() }
                            return if (s1 != null && s1 == s2) PackageManager.SIGNATURE_MATCH else PackageManager.SIGNATURE_NO_MATCH
                        }
                    }
                }
                return m.invoke(real, *a)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }
}
