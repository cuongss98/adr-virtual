package com.vspace.vams

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Message
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Virtual Activity Manager Service (phía client, chạy trong từng stub process).
 *
 * Kỹ thuật Stub Activity:
 *  1. Hook IActivityTaskManager.startActivity: Intent trỏ tới Activity Guest (không có trong Manifest Host)
 *     bị thay bằng Intent trỏ StubActivity$P<slot>, Intent gốc nhét vào extra EXTRA_TARGET.
 *  2. Hook ActivityThread.mH callback: khi system_server trả ClientTransaction/LaunchActivityItem,
 *     khôi phục Intent gốc và ActivityInfo của Guest để Instrumentation tạo đúng Activity Guest.
 *
 * Yêu cầu: minSdk 28 (ClientTransaction), HiddenApiBypass.
 */
object VAMS {
    private const val TAG = "VAMS"
    const val EXTRA_TARGET = "vs.target_intent"
    const val EXTRA_USER = "vs.user_id"
    const val EXTRA_SLOT = "vs.slot"
    private const val STUB_PREFIX = "com.vspace.vams.StubActivity\$P"
    private const val EXECUTE_TRANSACTION = 159 // ActivityThread.H.EXECUTE_TRANSACTION (API 28+)

    /** Guest đã cài: package -> (đường dẫn apk, user) */
    data class Guest(val pkg: String, val apkPath: String, val userId: Int)

    private lateinit var host: Context
    private val guests = HashMap<String, Guest>()
    @Volatile var slot = 0 // slot của process hiện tại

    // Manifest Host phải khai báo StubActivity$P0..P9, android:process=":p0".. tương ứng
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

    // ---------- Host UI gọi: khởi chạy launcher activity của Guest ----------
    fun launch(guestPkg: String, userId: Int, freeSlot: Int) {
        val g = guests[guestPkg] ?: error("Guest chưa cài: $guestPkg")
        val pi = host.packageManager.getPackageArchiveInfo(g.apkPath, PackageManager.GET_ACTIVITIES)
            ?: error("APK lỗi")
        val launcher = resolveLauncher(g.apkPath, guestPkg) ?: pi.activities?.firstOrNull()?.name
            ?: error("Không có Activity")
        val target = Intent(Intent.ACTION_MAIN).apply {
            component = ComponentName(guestPkg, launcher)
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        host.startActivity(wrap(target, userId, freeSlot).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun resolveLauncher(apk: String, pkg: String): String? {
        // Đọc bằng PackageManager sau khi parse apk: dùng queryIntentActivities không áp dụng cho apk chưa cài,
        // nên duyệt Activity có intent-filter LAUNCHER bằng cách dò tên phổ biến qua getPackageArchiveInfo.
        val info = host.packageManager.getPackageArchiveInfo(apk, PackageManager.GET_ACTIVITIES)
        return info?.activities?.firstOrNull { it.exported && it.name.contains("Main", true) }?.name
    }

    private fun wrap(target: Intent, userId: Int, s: Int): Intent =
        Intent().apply {
            component = ComponentName(host.packageName, STUB_PREFIX + s)
            putExtra(EXTRA_TARGET, target)
            putExtra(EXTRA_USER, userId)
            putExtra(EXTRA_SLOT, s)
        }

    // ---------- Hook 1: startActivity ----------
    private fun hookActivityTaskManager() {
        try {
            val atmCls = Class.forName("android.app.ActivityTaskManager")
            val singleton = atmCls.getDeclaredField("IActivityTaskManagerSingleton")
                .apply { isAccessible = true }.get(null)
            val sCls = Class.forName("android.util.Singleton")
            val mInstance = sCls.getDeclaredField("mInstance").apply { isAccessible = true }
            sCls.getMethod("get").invoke(singleton) // đảm bảo đã khởi tạo
            val real = mInstance.get(singleton)
            val iface = Class.forName("android.app.IActivityTaskManager")
            val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), AtmHandler(real))
            mInstance.set(singleton, proxy)
        } catch (t: Throwable) {
            Log.e(TAG, "hook ATM failed", t)
        }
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
                    // Với system_server, package gọi phải là package Host (tránh "Unknown package")
                    val ci = a.indexOfFirst { it is String }
                    if (ci >= 0) a[ci] = host.packageName
                }
            }
            try { return m.invoke(real, *a) }
            catch (e: InvocationTargetException) { throw e.targetException }
        }
    }

    // ---------- Hook 2: ActivityThread.mH ----------
    private fun hookHandler() {
        try {
            val atCls = Class.forName("android.app.ActivityThread")
            val at = atCls.getMethod("currentActivityThread").invoke(null)
            val mH = atCls.getDeclaredField("mH").apply { isAccessible = true }.get(at) as Handler
            val cbF = Handler::class.java.getDeclaredField("mCallback").apply { isAccessible = true }
            val prev = cbF.get(mH) as? Handler.Callback
            cbF.set(mH, Handler.Callback { msg ->
                if (msg.what == EXECUTE_TRANSACTION) restoreIntent(msg)
                prev?.handleMessage(msg) ?: false
            })
        } catch (t: Throwable) {
            Log.e(TAG, "hook mH failed", t)
        }
    }

    private fun restoreIntent(msg: Message) {
        try {
            val txn = msg.obj
            val items = txn.javaClass.getDeclaredMethod("getCallbacks").apply { isAccessible = true }
                .invoke(txn) as? List<*> ?: return
            for (item in items) {
                if (item == null || !item.javaClass.name.endsWith("LaunchActivityItem")) continue
                val cls = item.javaClass
                val intentF = cls.getDeclaredField("mIntent").apply { isAccessible = true }
                val stubIntent = intentF.get(item) as Intent
                val target = stubIntent.getParcelableExtra<Intent>(EXTRA_TARGET) ?: continue
                intentF.set(item, target)
                // Thay ActivityInfo bằng của Guest (theme, launchMode, tên class)
                val g = guests[target.component!!.packageName] ?: continue
                val aiF = cls.getDeclaredField("mInfo").apply { isAccessible = true }
                val stubInfo = aiF.get(item) as ActivityInfo
                aiF.set(item, buildGuestActivityInfo(g, target.component!!.className, stubInfo))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "restore intent failed", t)
        }
    }

    private fun buildGuestActivityInfo(g: Guest, className: String, stub: ActivityInfo): ActivityInfo {
        val parsed = host.packageManager.getPackageArchiveInfo(g.apkPath, PackageManager.GET_ACTIVITIES)!!
        val real = parsed.activities!!.first { it.name == className }
        real.applicationInfo.apply {
            sourceDir = g.apkPath
            publicSourceDir = g.apkPath
            uid = stub.applicationInfo.uid // uid thật của Host (kernel quyết định)
        }
        real.processName = stub.processName
        real.applicationInfo.nativeLibraryDir = File(g.apkPath).parent + "/lib"
        real.applicationInfo.dataDir = "${host.applicationInfo.dataDir}/virtual/user_${g.userId}/${g.pkg}"
        return real
    }

    /**
     * Instrumentation hook để nạp class Guest bằng ClassLoader riêng.
     * Gọi sau install(): thay mInstrumentation bằng GuestInstrumentation.
     */
    fun hookInstrumentation() {
        val atCls = Class.forName("android.app.ActivityThread")
        val at = atCls.getMethod("currentActivityThread").invoke(null)
        val f = atCls.getDeclaredField("mInstrumentation").apply { isAccessible = true }
        f.set(at, GuestInstrumentation(f.get(at) as android.app.Instrumentation))
    }

    private class GuestInstrumentation(val base: android.app.Instrumentation) : android.app.Instrumentation() {
        override fun newActivity(cl: ClassLoader, className: String, intent: Intent): Activity {
            // LoadedApk của Guest (tạo từ ApplicationInfo.sourceDir đã đổi) đã có ClassLoader đúng;
            // chỉ log để theo dõi và uỷ quyền.
            Log.d(TAG, "newActivity $className loader=${cl.javaClass.simpleName}")
            return base.newActivity(cl, className, intent)
        }
    }
}

/** Stub Activity mẫu: khai báo thêm P1..P9 y hệt, mỗi lớp 1 process trong Manifest. */
open class StubActivityBase : Activity()
