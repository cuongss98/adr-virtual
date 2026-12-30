package com.vspace.spoof

import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.telephony.TelephonyManager
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

data class DeviceProfile(
    val androidId: String,       // 16 ký tự hex
    val model: String,
    val manufacturer: String,
    val brand: String,
    val serial: String,
    val gaid: String,            // UUID
    val simOperatorName: String, // vd "Viettel"
    val simOperator: String,     // MCC+MNC vd "45204"
    val simCountryIso: String    // vd "vn"
)

/** Áp dụng trong stub process của từng instance (mỗi instance = 1 process riêng). */
object DeviceProfileSpoofer {

    @Volatile private var profile: DeviceProfile? = null

    fun apply(p: DeviceProfile) {
        profile = p
        HiddenApiBypass.addHiddenApiExemptions("L")
        spoofBuild(p)
        hookSettingsProvider("android_id", p.androidId)
        hookSettingsProvider("advertising_id", p.gaid) // GAID thực ra lấy qua GMS; xem ghi chú dưới
        hookTelephony(p)
    }

    // ---- Build.* ----
    private fun spoofBuild(p: DeviceProfile) {
        setStatic(Build::class.java, "MODEL", p.model)
        setStatic(Build::class.java, "MANUFACTURER", p.manufacturer)
        setStatic(Build::class.java, "BRAND", p.brand)
        setStatic(Build::class.java, "SERIAL", p.serial)
        setStatic(Build::class.java, "DEVICE", p.model.replace(' ', '_'))
        setStatic(Build::class.java, "PRODUCT", p.model.replace(' ', '_'))
        setStatic(Build::class.java, "FINGERPRINT",
            "${p.brand}/${p.model}/${p.model}:${Build.VERSION.RELEASE}/${Build.ID}/user:release-keys")
    }

    private fun setStatic(c: Class<*>, name: String, value: Any) {
        try {
            val f: Field = c.getDeclaredField(name)
            f.isAccessible = true
            f.set(null, value)
        } catch (t: Throwable) {
            android.util.Log.e("VS-Spoof", "Build.$name", t)
        }
    }

    // ---- Settings.Secure.ANDROID_ID ----
    // Settings.Secure đọc qua NameValueCache -> IContentProvider.call("GET_secure", name).
    // Bọc IContentProvider bằng Proxy và trả Bundle giả cho khoá cần giả.
    private val overrides = HashMap<String, String>()

    private fun hookSettingsProvider(key: String, value: String) {
        overrides[key] = value
        if (overrides.size > 1) return // đã hook
        try {
            val cacheF = Settings.Secure::class.java.getDeclaredField("sNameValueCache")
            cacheF.isAccessible = true
            val cache = cacheF.get(null)
            val holderF = cache.javaClass.getDeclaredField("mProviderHolder")
            holderF.isAccessible = true
            val holder = holderF.get(cache)
            val providerF = holder.javaClass.getDeclaredField("mContentProvider")
            providerF.isAccessible = true

            // Buộc holder nạp provider thật trước (gọi 1 lần đọc)
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null) as android.app.Application
            Settings.Secure.getString(app.contentResolver, "__probe")
            val real = providerF.get(holder) ?: error("provider null")

            val iface = Class.forName("android.content.IContentProvider")
            val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), object : InvocationHandler {
                override fun invoke(proxy: Any, m: Method, args: Array<out Any?>?): Any? {
                    if (m.name == "call" && args != null) {
                        val name = args.filterIsInstance<String>().lastOrNull() // arg "name" của call()
                        val v = name?.let { overrides[it] }
                        if (v != null) return Bundle().apply { putString("value", v) }
                    }
                    try { return m.invoke(real, *(args ?: emptyArray())) }
                    catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
                }
            })
            providerF.set(holder, proxy)
            // xoá cache cục bộ
            try {
                val vf = cache.javaClass.getDeclaredField("mValues"); vf.isAccessible = true
                (vf.get(cache) as MutableMap<*, *>).clear()
            } catch (_: Throwable) {}
        } catch (t: Throwable) {
            android.util.Log.e("VS-Spoof", "settings hook failed", t)
        }
    }

    // ---- SIM/nhà mạng: hook ITelephony thông qua ServiceManager cache ----
    private fun hookTelephony(p: DeviceProfile) {
        try {
            val smCls = Class.forName("android.os.ServiceManager")
            val sCache = smCls.getDeclaredField("sCache").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val cache = sCache.get(null) as MutableMap<String, android.os.IBinder>
            val realBinder = smCls.getMethod("getService", String::class.java)
                .invoke(null, "phone") as? android.os.IBinder ?: return
            val stubCls = Class.forName("com.android.internal.telephony.ITelephony\$Stub")
            val real = stubCls.getMethod("asInterface", android.os.IBinder::class.java).invoke(null, realBinder)
            val iface = Class.forName("com.android.internal.telephony.ITelephony")
            val fake = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface, android.os.IInterface::class.java)) { _, m, a ->
                if (m.name == "asBinder") return@newProxyInstance realBinder
                val r: Any? = when (m.name) {
                    "getNetworkOperatorForPhone", "getSimOperatorNumericForPhone" -> p.simOperator
                    "getSimOperatorName", "getNetworkOperatorName" -> p.simOperatorName
                    "getNetworkCountryIsoForPhone", "getSimCountryIsoForPhone" -> p.simCountryIso
                    else -> NO_OVERRIDE
                }
                if (r !== NO_OVERRIDE) r else try { m.invoke(real, *(a ?: emptyArray())) }
                catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
            }
            // TelephonyManager lấy service qua ServiceManager.getService (đọc sCache) -> asInterface
            // -> queryLocalInterface của binder giả trả về proxy.
            cache["phone"] = ProxyBinder(realBinder, fake)
        } catch (t: Throwable) {
            android.util.Log.e("VS-Spoof", "telephony hook failed", t)
        }
    }

    private val NO_OVERRIDE = Any()

    /** IBinder chuyển tiếp mọi thứ, nhưng queryLocalInterface trả về proxy giả. */
    private class ProxyBinder(private val real: android.os.IBinder, private val fake: Any) : android.os.IBinder by real {
        override fun queryLocalInterface(descriptor: String): android.os.IInterface? =
            (fake as? android.os.IInterface)
    }
}
