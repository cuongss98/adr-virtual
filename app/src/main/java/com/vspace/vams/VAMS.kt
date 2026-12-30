package com.vspace.vams

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Message
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Virtual Activity Manager Service (phÃ­a client, cháº¡y trong tá»«ng stub process).
 *
 * Ká»¹ thuáº­t Stub Activity:
 *  1. Hook IActivityTaskManager.startActivity: Intent trá» tá»›i Activity Guest (khÃ´ng cÃ³ trong Manifest Host)
 *     bá»‹ thay báº±ng Intent trá» StubActivity$P<slot>, Intent gá»‘c nhÃ©t vÃ o extra EXTRA_TARGET.
 *  2. Hook ActivityThread.mH callback: khi system_server tráº£ ClientTransaction/LaunchActivityItem,
 *     khÃ´i phá»¥c Intent gá»‘c vÃ  ActivityInfo cá»§a Guest Ä‘á»ƒ Instrumentation táº¡o Ä‘Ãºng Activity Guest.
 *
 * YÃªu cáº§u: minSdk 28 (ClientTransaction), HiddenApiBypass.
 */
object VAMS {
    private const val TAG = "VAMS"
    const val EXTRA_TARGET = "vs.target_intent"
    const val EXTRA_USER = "vs.user_id"
    const val EXTRA_SLOT = "vs.slot"
    private const val STUB_PREFIX = "com.vspace.vams.StubActivity\$P"
    private const val EXECUTE_TRANSACTION = 159 // ActivityThread.H.EXECUTE_TRANSACTION (API 28+)

    /** Guest Ä‘Ã£ cÃ i: package -> (Ä‘Æ°á»ng dáº«n apk, user) */
    data class Guest(val pkg: String, val apkPath: String, val userId: Int)

    private lateinit var host: Context
    private val guests = HashMap<String, Guest>()
    @Volatile var slot = 0 // slot cá»§a process hiá»‡n táº¡i

    // Manifest Host pháº£i khai bÃ¡o StubActivity$P0..P9, android:process=":p0".. tÆ°Æ¡ng á»©ng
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

    // ---------- Host UI gá»i: khá»Ÿi cháº¡y launcher activity cá»§a Guest ----------
    fun launch(guestPkg: String, userId: Int, freeSlot: Int) {
        val g = guests[guestPkg] ?: error("Guest chÆ°a cÃ i: $guestPkg")
        val pi = host.packageManager.getPackageArchiveInfo(g.apkPath, PackageManager.GET_ACTIVITIES)
            ?: error("APK lá»—i")
        val launcher = resolveLauncher(g.apkPath, guestPkg) ?: pi.activities?.firstOrNull()?.name
            ?: error("KhÃ´ng cÃ³ Activity")
        val target = Intent(Intent.ACTION_MAIN).apply {
            component = ComponentName(guestPkg, launcher)
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        host.startActivity(wrap(target, userId, freeSlot).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun resolveLauncher(apk: String, pkg: String): String? {
        // Äá»c báº±ng PackageManager sau khi parse apk: dÃ¹ng queryIntentActivities khÃ´ng Ã¡p dá»¥ng cho apk chÆ°a cÃ i,
        // nÃªn duyá»‡t Activity cÃ³ intent-filter LAUNCHER báº±ng cÃ¡ch dÃ² tÃªn phá»• biáº¿n qua getPackageArchiveInfo.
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
            sCls.getMethod("get").invoke(singleton) // Ä‘áº£m báº£o Ä‘Ã£ khá»Ÿi táº¡o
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
                    // Vá»›i system_server, package gá»i pháº£i lÃ  package Host (trÃ¡nh "Unknown package")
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
                // Thay ActivityInfo báº±ng cá»§a Guest (theme, launchMode, tÃªn class)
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
            uid = stub.applicationInfo.uid // uid tháº­t cá»§a Host (kernel quyáº¿t Ä‘á»‹nh)
        }
        real.processName = stub.processName
        real.applicationInfo.nativeLibraryDir = java.io.File(g.apkPath).parent + "/lib"
        real.applicationInfo.dataDir = "${host.applicationInfo.dataDir}/virtual/user_${g.userId}/${g.pkg}"
        return real
    }

    /**
     * Instrumentation hook Ä‘á»ƒ náº¡p class Guest báº±ng ClassLoader riÃªng (DexClassLoader cá»§a apk Guest).
     * Gá»i sau install(): thay mInstrumentation báº±ng GuestInstrumentation.
     */
    fun hookInstrumentation() {
        val atCls = Class.forName("android.app.ActivityThread")
        val at = atCls.getMethod("currentActivityThread").invoke(null)
        val f = atCls.getDeclaredField("mInstrumentation").apply { isAccessible = true }
        f.set(at, GuestInstrumentation(f.get(at) as android.app.Instrumentation))
    }

    private class GuestInstrumentation(val base: android.app.Instrumentation) : android.app.Instrumentation() {
        override fun newActivity(cl: ClassLoader, className: String, intent: Intent): Activity {
            // LoadedApk cá»§a Guest (táº¡o tá»« ApplicationInfo.sourceDir Ä‘Ã£ Ä‘á»•i) Ä‘Ã£ cÃ³ ClassLoader Ä‘Ãºng;
            // chá»‰ log Ä‘á»ƒ theo dÃµi vÃ  uá»· quyá»n.
            Log.d(TAG, "newActivity $className loader=${cl.javaClass.simpleName}")
            return base.newActivity(cl, className, intent)
        }
    }
}

/** Stub Activity máº«u: khai bÃ¡o thÃªm P1..P9 y há»‡t, má»—i lá»›p 1 process trong Manifest. */
open class StubActivityBase : Activity()

