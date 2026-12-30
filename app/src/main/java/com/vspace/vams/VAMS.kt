package com.vspace.vams

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import com.vspace.core.VirtualCore
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Virtual Activity Manager Service (phía client, chạy trong từng stub process).
 *
 * Hỗ trợ cả API 28-34 (ClientTransaction.getCallbacks / mActivityCallbacks)
 * và API 35-36 / HyperOS 3 (ClientTransaction.getTransactionItems / mTransactionItems).
 */
object VAMS {
    private const val TAG = "VAMS"
    const val EXTRA_TARGET = "vs.target_intent"
    const val EXTRA_USER = "vs.user_id"
    const val EXTRA_SLOT = "vs.slot"
    private const val STUB_PREFIX = "com.vspace.vams.StubActivity\$P"
    private const val EXECUTE_TRANSACTION = 159 // ActivityThread.H.EXECUTE_TRANSACTION (API 28+)

    data class Guest(val pkg: String, val apkPath: String, val userId: Int)

    private lateinit var host: Context
    private val guests = HashMap<String, Guest>()
    @Volatile var slot = 0

    const val SLOT_COUNT = 10

    fun register(g: Guest) { guests[g.pkg] = g }
    fun guestOf(pkg: String): Guest? = guests[pkg]

    fun initHost(hostContext: Context) { host = hostContext.applicationContext ?: hostContext }

    fun install(hostContext: Context, processSlot: Int) {
        initHost(hostContext)
        slot = processSlot
        HiddenApiBypass.addHiddenApiExemptions("L")
        hookActivityTaskManager()
        hookHandler()
    }

    fun launch(guestPkg: String, userId: Int, freeSlot: Int) {
        val g = guests[guestPkg] ?: error("Guest chưa cài: $guestPkg")
        val pi = host.packageManager.getPackageArchiveInfo(g.apkPath, PackageManager.GET_ACTIVITIES)
            ?: error("APK lỗi: không đọc được danh sách Activity")
        val launcher = resolveLauncher(g.apkPath, guestPkg)
            ?: pi.activities?.firstOrNull()?.name
            ?: error("Không tìm thấy Activity khởi chạy trong $guestPkg")
        val target = Intent(Intent.ACTION_MAIN).apply {
            component = ComponentName(guestPkg, launcher)
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        host.startActivity(wrap(target, userId, freeSlot).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun resolveTargetActivity(pkg: String, className: String): String {
        try {
            val ai = host.packageManager.getActivityInfo(ComponentName(pkg, className), 0)
            if (!ai.targetActivity.isNullOrBlank()) return ai.targetActivity
        } catch (_: Throwable) {}
        return className
    }

    private fun resolveLauncher(apk: String, pkg: String): String? {
        // 1) Nếu app đang được cài trên máy thật (nhân bản), lấy đúng LAUNCHER activity từ hệ thống
        //    (và giải mã <activity-alias> sang targetActivity thật)
        try {
            val cn = host.packageManager.getLaunchIntentForPackage(pkg)?.component
            if (cn != null && cn.className.isNotBlank()) {
                return resolveTargetActivity(cn.packageName, cn.className)
            }
        } catch (_: Throwable) {}

        // 2) Dự phòng: dò trong archive APK
        val info = host.packageManager.getPackageArchiveInfo(apk, PackageManager.GET_ACTIVITIES)
        val acts = info?.activities ?: return null
        return acts.firstOrNull { it.exported && (it.name.contains("Main", true) || it.name.contains("Launch", true)) }?.name
            ?: acts.firstOrNull { it.exported }?.name
            ?: acts.firstOrNull()?.name
    }

    private fun wrap(target: Intent, userId: Int, s: Int): Intent =
        Intent().apply {
            component = ComponentName(host.packageName, STUB_PREFIX + s)
            putExtra(EXTRA_TARGET, target)
            putExtra(EXTRA_USER, userId)
            putExtra(EXTRA_SLOT, s)
        }

    // ---------- Hook 1: IActivityTaskManager.startActivity ----------
    private fun hookActivityTaskManager() {
        val atmCls = Class.forName("android.app.ActivityTaskManager")
        val singleton = atmCls.getDeclaredField("IActivityTaskManagerSingleton")
            .apply { isAccessible = true }.get(null)
        val sCls = Class.forName("android.util.Singleton")
        val mInstance = sCls.getDeclaredField("mInstance").apply { isAccessible = true }
        sCls.getMethod("get").invoke(singleton)
        val real = mInstance.get(singleton)
        val iface = Class.forName("android.app.IActivityTaskManager")
        val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), AtmHandler(real))
        mInstance.set(singleton, proxy)
    }

    private class AtmHandler(val real: Any?) : InvocationHandler {
        override fun invoke(proxy: Any, m: Method, args: Array<out Any?>?): Any? {
            val a: Array<Any?> = arrayOfNulls<Any?>(args?.size ?: 0).also { r -> args?.forEachIndexed { i, v -> r[i] = v } }
            if (m.name == "startActivity") {
                val i = a.indexOfFirst { it is Intent }
                val orig = a.getOrNull(i) as? Intent
                val cn = orig?.component
                if (orig != null && cn != null && guests.containsKey(cn.packageName)) {
                    val userId = guests[cn.packageName]!!.userId
                    a[i] = wrap(orig, userId, slot)
                    val ci = a.indexOfFirst { it is String }
                    if (ci >= 0) a[ci] = host.packageName
                }
            }
            for (idx in a.indices) {
                val v = a[idx]
                if (v is String && guests.containsKey(v)) {
                    a[idx] = host.packageName
                } else if (v != null && v.javaClass.name == "android.content.AttributionSource") {
                    VBinderFixer.fixAttributionSource(v, host.packageName)
                }
            }
            try { return m.invoke(real, *a) }
            catch (e: InvocationTargetException) {
                val target = e.targetException
                if (target is SecurityException &&
                    (m.name == "registerScreenCaptureObserver" || m.name == "unregisterScreenCaptureObserver")
                ) {
                    Log.w(TAG, "ignored ${m.name} SecurityException: ${target.message}")
                    return null
                }
                throw target
            }
        }
    }

    // ---------- Hook 2: ActivityThread.mH ----------
    private fun hookHandler() {
        val atCls = Class.forName("android.app.ActivityThread")
        val at = atCls.getMethod("currentActivityThread").invoke(null)
        val mH = atCls.getDeclaredField("mH").apply { isAccessible = true }.get(at) as Handler
        val cbF = Handler::class.java.getDeclaredField("mCallback").apply { isAccessible = true }
        val prev = cbF.get(mH) as? Handler.Callback
        cbF.set(mH, Handler.Callback { msg ->
            if (msg.what == EXECUTE_TRANSACTION) restoreIntent(msg)
            prev?.handleMessage(msg) ?: false
        })
    }

    private fun extractTransactionItems(txn: Any): List<Any?> {
        val cls = txn.javaClass
        // Android 15 / 16 (HyperOS 3): getTransactionItems() / mTransactionItems
        for (methodName in listOf("getTransactionItems", "getCallbacks")) {
            try {
                val m = cls.getDeclaredMethod(methodName).apply { isAccessible = true }
                val res = m.invoke(txn) as? List<*>
                if (!res.isNullOrEmpty()) return res
            } catch (_: Throwable) {}
        }
        // Fallback trực tiếp qua field
        for (fieldName in listOf("mTransactionItems", "mActivityCallbacks")) {
            try {
                val f = cls.getDeclaredField(fieldName).apply { isAccessible = true }
                val res = f.get(txn) as? List<*>
                if (!res.isNullOrEmpty()) return res
            } catch (_: Throwable) {}
        }
        return emptyList()
    }

    @Suppress("DEPRECATION")
    private fun restoreIntent(msg: Message) {
        try {
            val txn = msg.obj ?: return
            val items = extractTransactionItems(txn)
            if (items.isEmpty()) {
                VirtualCore.appendLog("[VAMS] Không đọc được items trong ClientTransaction (${txn.javaClass.name})")
                return
            }
            for (item in items) {
                if (item == null || !item.javaClass.name.endsWith("LaunchActivityItem")) continue
                val cls = item.javaClass
                val intentF = cls.getDeclaredField("mIntent").apply { isAccessible = true }
                val stubIntent = intentF.get(item) as? Intent ?: continue
                val target = if (Build.VERSION.SDK_INT >= 33) {
                    stubIntent.getParcelableExtra(EXTRA_TARGET, Intent::class.java)
                } else {
                    stubIntent.getParcelableExtra(EXTRA_TARGET)
                } ?: continue

                val g = target.component?.packageName?.let { guests[it] }
                if (g == null) {
                    VirtualCore.appendLog("[VAMS] Không tìm thấy guest cho ${target.component}")
                    continue
                }
                val aiF = cls.getDeclaredField("mInfo").apply { isAccessible = true }
                val stubInfo = aiF.get(item) as ActivityInfo
                val resolvedClass = resolveTargetActivity(g.pkg, target.component!!.className)
                val guestInfo = buildGuestActivityInfo(g, resolvedClass, stubInfo)
                target.component = ComponentName(g.pkg, guestInfo.name)
                intentF.set(item, target)
                aiF.set(item, guestInfo)
                VirtualCore.appendLog("[VAMS] Restored -> ${target.component?.flattenToShortString()}")
            }
        } catch (t: Throwable) {
            val err = "[VAMS] restoreIntent lỗi: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, err, t)
            VirtualCore.appendLog(err)
        }
    }

    fun applyGuestAppInfo(ai: android.content.pm.ApplicationInfo, g: Guest, stubApp: android.content.pm.ApplicationInfo?) {
        ai.sourceDir = g.apkPath
        ai.publicSourceDir = g.apkPath
        val splits = com.vspace.core.GuestInstaller.splitPathsFor(g.apkPath)
        if (!splits.isNullOrEmpty()) {
            ai.splitSourceDirs = splits
            ai.splitPublicSourceDirs = splits
            ai.splitNames = splits.map { File(it).nameWithoutExtension.removePrefix("split_") }.toTypedArray()
        } else {
            ai.splitSourceDirs = null
            ai.splitPublicSourceDirs = null
            ai.splitNames = null
        }
        ai.uid = stubApp?.uid ?: android.os.Process.myUid()
        ai.nativeLibraryDir = File(g.apkPath).parent + "/lib"
        ai.dataDir = "${host.applicationInfo.dataDir}/virtual/user_${g.userId}/${g.pkg}"
        File(ai.dataDir).mkdirs()
        if (Build.VERSION.SDK_INT >= 24) {
            ai.deviceProtectedDataDir = "${ai.dataDir}/de"
            File(ai.deviceProtectedDataDir).mkdirs()
        }
        // Copy primaryCpuAbi / secondaryCpuAbi nếu null để LoadedApk / ART không lỗi ABI
        if (stubApp != null) {
            try {
                val aiCls = android.content.pm.ApplicationInfo::class.java
                for (fieldName in listOf("primaryCpuAbi", "secondaryCpuAbi")) {
                    val f = aiCls.getDeclaredField(fieldName).apply { isAccessible = true }
                    if (f.get(ai) == null) f.set(ai, f.get(stubApp))
                }
            } catch (_: Throwable) {}
        }
    }

    private val initializedGuests = HashSet<String>()
    private val appOnCreateDone = HashSet<String>()
    @Volatile var activeGuestPkg: String? = null
        private set

    private fun buildGuestActivityInfo(g: Guest, className: String, stub: ActivityInfo): ActivityInfo {
        val parsed = host.packageManager.getPackageArchiveInfo(
            g.apkPath,
            PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA
        )!!
        val acts = parsed.activities ?: error("APK không có danh sách Activity: ${g.apkPath}")
        val real = acts.firstOrNull { it.name == className }
            ?: acts.firstOrNull { it.exported }
            ?: acts.firstOrNull()
            ?: error("Không thấy Activity $className trong ${g.apkPath}")
        applyGuestAppInfo(real.applicationInfo, g, stub.applicationInfo)
        real.processName = stub.processName
        return real
    }

    private fun ensureGuestInitialized(app: android.app.Application?, pkg: String?) {
        if (app == null || pkg == null || app.javaClass.name == "com.vspace.core.VirtualCore") return
        val g = guests[pkg] ?: return
        if (!initializedGuests.add(g.pkg)) return
        activeGuestPkg = g.pkg

        try {
            val atCls = Class.forName("android.app.ActivityThread")
            val at = atCls.getMethod("currentActivityThread").invoke(null)
            atCls.getDeclaredField("mInitialApplication").apply { isAccessible = true }.set(at, app)
            val boundApp = atCls.getDeclaredField("mBoundApplication").apply { isAccessible = true }.get(at)
            if (boundApp != null) {
                boundApp.javaClass.getDeclaredField("processName").apply { isAccessible = true }.set(boundApp, g.pkg)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "set mInitialApplication/processName failed: ${t.javaClass.simpleName}: ${t.message}")
        }

        val pi = try {
            host.packageManager.getPackageArchiveInfo(
                g.apkPath,
                PackageManager.GET_PROVIDERS or PackageManager.GET_META_DATA
            )
        } catch (t: Throwable) {
            Log.w(TAG, "parse guest providers failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        val mainProc = pi?.applicationInfo?.processName
        val providers = pi?.providers
            ?.filter { p ->
                p.enabled && (p.processName == null || p.processName == g.pkg || p.processName == mainProc)
            }
            ?.sortedByDescending { it.initOrder }
            ?: emptyList()

        val curProc = android.app.Application.getProcessName()
        var ok = 0
        for (p in providers) {
            try {
                if (p.applicationInfo != null) {
                    applyGuestAppInfo(p.applicationInfo, g, host.applicationInfo)
                } else {
                    p.applicationInfo = app.applicationInfo
                }
                p.processName = curProc
                val cls = app.classLoader.loadClass(p.name)
                val provider = cls.getDeclaredConstructor().apply { isAccessible = true }
                    .newInstance() as android.content.ContentProvider
                provider.attachInfo(app, p)
                ok++
            } catch (t: Throwable) {
                Log.w(TAG, "provider ${p.name} failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        VirtualCore.appendLog("[VAMS] GuestApp=${app.javaClass.name} providers=$ok/${providers.size}")
    }

    fun hookInstrumentation() {
        val atCls = Class.forName("android.app.ActivityThread")
        val at = atCls.getMethod("currentActivityThread").invoke(null)
        val f = atCls.getDeclaredField("mInstrumentation").apply { isAccessible = true }
        f.set(at, GuestInstrumentation(f.get(at) as android.app.Instrumentation))
    }

    private class GuestInstrumentation(val base: android.app.Instrumentation) : android.app.Instrumentation() {
        override fun newActivity(cl: ClassLoader, className: String, intent: Intent): Activity {
            Log.d(TAG, "newActivity $className loader=${cl.javaClass.simpleName}")
            return try {
                base.newActivity(cl, className, intent)
            } catch (t: Throwable) {
                VirtualCore.recordCrash(host, "newActivity($className)", t)
                throw t
            }
        }

        private fun ensureApplicationOnCreate(
            app: android.app.Application?,
            fromActivity: Boolean
        ) {
            if (app == null || app.javaClass.name == "com.vspace.core.VirtualCore") return
            val pkg = app.packageName ?: return
            ensureGuestInitialized(app, pkg)
            if (!appOnCreateDone.add(pkg)) return
            VirtualCore.appendLog(
                "[VAMS] callAppOnCreate(${app.javaClass.name}) from=${if (fromActivity) "activity" else "system"} proc=${android.app.Application.getProcessName()}"
            )
            try {
                base.callApplicationOnCreate(app)
                VirtualCore.appendLog("[VAMS] appOnCreate OK")
            } catch (t: Throwable) {
                VirtualCore.recordCrash(host, "callApplicationOnCreate(${app.javaClass.name})", t)
                throw t
            }
        }

        override fun callApplicationOnCreate(app: android.app.Application) {
            VBinderFixer.fixContext(app, host.packageName)
            VBinderFixer.fixMtkResources(app.resources, host.packageName)
            if (app.javaClass.name == "com.vspace.core.VirtualCore") {
                base.callApplicationOnCreate(app)
            } else {
                ensureApplicationOnCreate(app, fromActivity = false)
            }
        }

        override fun callActivityOnCreate(activity: Activity, icicle: Bundle?) {
            VBinderFixer.fixContext(activity, host.packageName)
            VBinderFixer.fixContext(activity.application, host.packageName)
            VBinderFixer.fixMtkResources(activity.resources, host.packageName)
            VBinderFixer.fixMtkResources(activity.application?.resources, host.packageName)
            ensureApplicationOnCreate(activity.application, fromActivity = true)
            base.callActivityOnCreate(activity, icicle)
        }

        override fun callActivityOnCreate(
            activity: Activity,
            icicle: Bundle?,
            persistentState: android.os.PersistableBundle?
        ) {
            VBinderFixer.fixContext(activity, host.packageName)
            VBinderFixer.fixContext(activity.application, host.packageName)
            VBinderFixer.fixMtkResources(activity.resources, host.packageName)
            VBinderFixer.fixMtkResources(activity.application?.resources, host.packageName)
            ensureApplicationOnCreate(activity.application, fromActivity = true)
            base.callActivityOnCreate(activity, icicle, persistentState)
        }

        override fun onException(obj: Any?, e: Throwable): Boolean {
            VirtualCore.recordCrash(host, "onException(${obj?.javaClass?.name})", e)
            return super.onException(obj, e)
        }
    }
}

/**
 * Nếu màn hình này hiện ra tức là LaunchActivityItem chưa được chuyển sang Guest Activity.
 * Hiển thị log chẩn đoán ngay trên màn hình thay vì màn hình đen!
 */
open class StubActivityBase : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(VAMS.EXTRA_TARGET, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(VAMS.EXTRA_TARGET)
        }
        val text = buildString {
            appendLine("VirtualSpace — Chưa chuyển được sang app khách")
            appendLine("Android API: ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})")
            appendLine("Process: ${android.app.Application.getProcessName()}")
            appendLine("Target Intent: ${target?.component?.flattenToShortString() ?: "null"}")
            appendLine()
            appendLine("--- Log khởi tạo ---")
            appendLine(VirtualCore.lastInitLog.ifEmpty { "(trống)" })
        }
        val tv = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(24, 24, 32))
            textSize = 13f
            setPadding(40, 120, 40, 40)
            setTextIsSelectable(true)
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.rgb(24, 24, 32))
            addView(tv)
        })
    }
}
