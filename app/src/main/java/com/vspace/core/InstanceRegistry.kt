package com.vspace.core

import android.content.Context
import java.io.File
import java.util.Properties
import java.util.UUID
import kotlin.random.Random

/** Một bản sao app khách. Mỗi instance gắn cố định 1 slot (= 1 stub process :pN). */
data class Instance(
    val slot: Int, val pkg: String, val userId: Int, val apkPath: String,
    val androidId: String, val gaid: String, val model: String,
    val manufacturer: String, val serial: String
)

/** Lưu bền vào virtual/instances/p<slot>.properties — đọc được từ mọi process. */
class InstanceRegistry(ctx: Context) {
    private val dir = File(ctx.dataDir, "virtual/instances").apply { mkdirs() }

    fun all(): List<Instance> = (0 until 10).mapNotNull { get(it) }

    fun get(slot: Int): Instance? {
        val f = File(dir, "p$slot.properties")
        if (!f.exists()) return null
        val p = Properties().apply { f.inputStream().use { load(it) } }
        return Instance(slot, p["pkg"] as String, (p["user"] as String).toInt(), p["apk"] as String,
            p["aid"] as String, p["gaid"] as String, p["model"] as String,
            p["mfr"] as String, p["serial"] as String)
    }

    fun create(pkg: String, apk: String): Instance {
        val used = all()
        val slot = (0 until 10).firstOrNull { s -> used.none { it.slot == s } }
            ?: error("Hết slot (tối đa 10 instance)")
        val user = used.count { it.pkg == pkg }
        val devices = listOf("Pixel 7" to "Google", "SM-S918B" to "samsung", "M2102J20SG" to "Xiaomi", "CPH2451" to "OPPO")
        val (model, mfr) = devices[Random.nextInt(devices.size)]
        val inst = Instance(slot, pkg, user, apk,
            androidId = (1..16).map { "0123456789abcdef"[Random.nextInt(16)] }.joinToString(""),
            gaid = UUID.randomUUID().toString(), model = model, manufacturer = mfr,
            serial = (1..10).map { "ABCDEFGHJKLMNPQRSTUVWXYZ0123456789"[Random.nextInt(34)] }.joinToString(""))
        Properties().apply {
            setProperty("pkg", pkg); setProperty("user", user.toString()); setProperty("apk", apk)
            setProperty("aid", inst.androidId); setProperty("gaid", inst.gaid)
            setProperty("model", model); setProperty("mfr", mfr); setProperty("serial", inst.serial)
            File(dir, "p$slot.properties").outputStream().use { store(it, null) }
        }
        return inst
    }

    fun remove(slot: Int) {
        File(dir, "p$slot.properties").delete()
    }
}
