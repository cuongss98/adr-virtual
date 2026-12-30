package com.vspace.vams

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.IBinder
import android.os.IInterface
import android.provider.Settings
import android.util.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Sửa tên package gọi sang system_server (opPackageName / AttributionSource / Binder args)
 * để tránh SecurityException: Package <guestPkg> does not belong to <hostUid>.
 * Giữ nguyên mBasePackageName và mPackageInfo để getPackageName() vẫn trả về package khách.
 */
object VBinderFixer {
    private const val TAG = "VBinderFixer"

    fun fixContext(ctx: Context?, hostPkg: String) {
        if (ctx == null) return
        var cur: Context? = ctx
        var depth = 0
        while (cur is ContextWrapper && depth < 12) {
            cur = cur.baseContext
            depth++
        }
        if (cur != null && cur.javaClass.name == "android.app.ContextImpl") {
            try {
                cur.javaClass.getDeclaredField("mOpPackageName").apply {
                    isAccessible = true
                    set(cur, hostPkg)
                }
            } catch (_: Throwable) {}

            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    val attr = cur.javaClass.getDeclaredField("mAttributionSource").apply {
                        isAccessible = true
                    }.get(cur)
                    fixAttributionSource(attr, hostPkg)
                } catch (_: Throwable) {}
            }

            try {
                val resolver = cur.javaClass.getDeclaredField("mContentResolver").apply {
                    isAccessible = true
                }.get(cur)
                if (resolver != null) {
                    val pkgF = Class.forName("android.content.ContentResolver")
                        .getDeclaredField("mPackageName").apply { isAccessible = true }
                    val pkg = pkgF.get(resolver) as? String
                    if (pkg != null && VAMS.guestOf(pkg) != null) {
                        pkgF.set(resolver, hostPkg)
                    }
                }
            } catch (_: Throwable) {}
        }

        val appCtx = try { ctx.applicationContext } catch (_: Throwable) { null }
        if (appCtx != null && appCtx !== ctx) {
            fixContext(appCtx, hostPkg)
        }
    }

    fun fixAttributionSource(obj: Any?, hostPkg: String) {
        if (obj == null || obj.javaClass.name != "android.content.AttributionSource") return
        try {
            val state = obj.javaClass.getDeclaredField("mAttributionSourceState").apply {
                isAccessible = true
            }.get(obj) ?: return
            fixAttributionSourceState(state, hostPkg)
        } catch (_: Throwable) {}
    }

    private fun fixAttributionSourceState(state: Any?, hostPkg: String) {
        if (state == null) return
        try {
            val pkgF = state.javaClass.getDeclaredField("packageName").apply { isAccessible = true }
            val pkg = pkgF.get(state) as? String
            if (pkg != null && VAMS.guestOf(pkg) != null) {
                pkgF.set(state, hostPkg)
            }
        } catch (_: Throwable) {}

        try {
            val nextF = state.javaClass.getDeclaredField("next").apply { isAccessible = true }
            val nextVal = nextF.get(state)
            if (nextVal is Array<*>) {
                for (item in nextVal) {
                    if (item == null) continue
                    if (item.javaClass.name == "android.content.AttributionSource") {
                        fixAttributionSource(item, hostPkg)
                    } else {
                        fixAttributionSourceState(item, hostPkg)
                    }
                }
            }
        } catch (_: Throwable) {}
    }

    fun hookSystemServices(hostPkg: String) {
        hookActivityManagerSingleton(hostPkg)

        val services = listOf(
            "appops" to "com.android.internal.app.IAppOpsService",
            "activity" to "android.app.IActivityManager",
            "notification" to "android.app.INotificationManager",
            "connectivity" to "android.net.IConnectivityManager",
            "autofill" to "android.view.autofill.IAutoFillManager",
            "clipboard" to "android.content.IClipboard",
            "audio" to "android.media.IAudioService",
            "content" to "android.content.IContentService",
            "alarm" to "android.app.IAlarmManager",
            "power" to "android.os.IPowerManager",
            "jobscheduler" to "android.app.job.IJobScheduler",
            "user" to "android.os.IUserManager",
            "account" to "android.accounts.IAccountManager"
        )

        val smCls = try {
            Class.forName("android.os.ServiceManager")
        } catch (t: Throwable) {
            Log.e(TAG, "ServiceManager not found", t)
            return
        }
        val getService = try {
            smCls.getMethod("getService", String::class.java)
        } catch (_: Throwable) { return }
        @Suppress("UNCHECKED_CAST")
        val cache = try {
            smCls.getDeclaredField("sCache").apply { isAccessible = true }.get(null) as? MutableMap<String, IBinder>
        } catch (_: Throwable) { null } ?: return

        for ((name, ifaceName) in services) {
            try {
                hookService(name, ifaceName, hostPkg, getService, cache)
            } catch (t: Throwable) {
                Log.w(TAG, "hook service $name failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun hookActivityManagerSingleton(hostPkg: String) {
        try {
            val amCls = Class.forName("android.app.ActivityManager")
            val singleton = amCls.getDeclaredField("IActivityManagerSingleton")
                .apply { isAccessible = true }.get(null) ?: return
            val sCls = Class.forName("android.util.Singleton")
            sCls.getMethod("get").invoke(singleton)
            val mInstance = sCls.getDeclaredField("mInstance").apply { isAccessible = true }
            val real = mInstance.get(singleton) ?: return
            val iface = Class.forName("android.app.IActivityManager")
            val proxy = Proxy.newProxyInstance(
                iface.classLoader,
                arrayOf(iface),
                PackageFixHandler(real, hostPkg, null)
            )
            mInstance.set(singleton, proxy)
        } catch (t: Throwable) {
            Log.w(TAG, "hook IActivityManagerSingleton failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun hookService(
        name: String,
        ifaceName: String,
        hostPkg: String,
        getService: Method,
        cache: MutableMap<String, IBinder>
    ) {
        val realBinder = getService.invoke(null, name) as? IBinder ?: return
        if (realBinder is ProxyBinder) return
        val stubCls = Class.forName("$ifaceName\$Stub")
        val real = stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, realBinder) ?: return
        val iface = Class.forName(ifaceName)
        val proxy = Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface, IInterface::class.java),
            PackageFixHandler(real, hostPkg, realBinder)
        )
        cache[name] = ProxyBinder(realBinder, proxy)
    }

    fun hookSettingsProviders(ctx: Context, hostPkg: String) {
        val entries: List<Pair<Class<*>, () -> Unit>> = listOf(
            Settings.System::class.java to { Settings.System.getString(ctx.contentResolver, "__probe") },
            Settings.Global::class.java to { Settings.Global.getString(ctx.contentResolver, "__probe") },
            Settings.Secure::class.java to { Settings.Secure.getString(ctx.contentResolver, "__probe") }
        )
        for ((cls, probe) in entries) {
            try {
                probe()
                val cacheF = cls.getDeclaredField("sNameValueCache").apply { isAccessible = true }
                val cache = cacheF.get(null) ?: continue
                val holderF = cache.javaClass.getDeclaredField("mProviderHolder").apply { isAccessible = true }
                val holder = holderF.get(cache) ?: continue
                val providerF = holder.javaClass.getDeclaredField("mContentProvider").apply { isAccessible = true }
                val real = providerF.get(holder) ?: continue
                if (Proxy.isProxyClass(real.javaClass)) continue
                val iface = Class.forName("android.content.IContentProvider")
                val proxy = Proxy.newProxyInstance(
                    iface.classLoader,
                    arrayOf(iface),
                    PackageFixHandler(real, hostPkg, null)
                )
                providerF.set(holder, proxy)
            } catch (t: Throwable) {
                Log.w(TAG, "hook settings provider ${cls.simpleName} failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    fun sanitizeArgs(args: Array<out Any?>?, hostPkg: String): Array<Any?> =
        arrayOfNulls<Any?>(args?.size ?: 0).also { out ->
            args?.forEachIndexed { idx, v ->
                out[idx] = when {
                    v is String && VAMS.guestOf(v) != null -> hostPkg
                    v != null && v.javaClass.name == "android.content.AttributionSource" -> {
                        fixAttributionSource(v, hostPkg)
                        v
                    }
                    else -> v
                }
            }
        }

    private fun wrapContentProviderHolder(holder: Any, hostPkg: String) {
        try {
            val providerF = holder.javaClass.getDeclaredField("provider").apply { isAccessible = true }
            val realProvider = providerF.get(holder) ?: return
            if (Proxy.isProxyClass(realProvider.javaClass)) return
            val iface = Class.forName("android.content.IContentProvider")
            val proxy = Proxy.newProxyInstance(
                iface.classLoader,
                arrayOf(iface),
                PackageFixHandler(realProvider, hostPkg, null)
            )
            providerF.set(holder, proxy)
        } catch (_: Throwable) {}
    }

    private class PackageFixHandler(
        private val real: Any,
        private val hostPkg: String,
        private val realBinder: IBinder?
    ) : InvocationHandler {
        override fun invoke(proxy: Any, m: Method, args: Array<out Any?>?): Any? {
            if (realBinder != null && m.name == "asBinder") return realBinder
            val a = sanitizeArgs(args, hostPkg)
            return try {
                val result = m.invoke(real, *a)
                if (result != null && (m.name == "getContentProvider" || m.name == "getContentProviderExternal")) {
                    wrapContentProviderHolder(result, hostPkg)
                }
                result
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }

    private class ProxyBinder(
        private val real: IBinder,
        private val fake: Any
    ) : IBinder by real {
        override fun queryLocalInterface(descriptor: String): IInterface? =
            fake as? IInterface
    }
}
