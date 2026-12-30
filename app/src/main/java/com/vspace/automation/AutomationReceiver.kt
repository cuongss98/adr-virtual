package com.vspace.automation

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.vspace.core.VirtualCore
import com.vspace.vams.VAMS
import java.io.File
import java.util.UUID

/**
 * Giao diện tự động hóa qua Broadcast (adb / script / Accessibility app bên ngoài).
 *   adb shell am broadcast -n com.vspace/.automation.AutomationReceiver -a com.vspace.LIST --es token <TOKEN>
 *   ... -a com.vspace.LAUNCH --ei slot 0 --es token <TOKEN>
 *   ... -a com.vspace.STOP   --ei slot 0 --es token <TOKEN>
 * Kết quả trả qua resultData (adb in "data=").
 * Token ngẫu nhiên lưu ở virtual/token, hiển thị trong MainActivity, chặn app lạ gọi lệnh.
 */
class AutomationReceiver : BroadcastReceiver() {
    companion object {
        fun token(ctx: Context): String {
            val f = File(ctx.dataDir, "virtual/token")
            if (!f.exists()) { f.parentFile!!.mkdirs(); f.writeText(UUID.randomUUID().toString()) }
            return f.readText()
        }
    }

    override fun onReceive(ctx: Context, i: Intent) {
        if (i.getStringExtra("token") != token(ctx)) { setResult(403, "bad token", null); return }
        val slot = i.getIntExtra("slot", -1)
        val reg = VirtualCore.registry
        when (i.action) {
            "com.vspace.LIST" -> setResult(200, reg.all().joinToString("\n") {
                "slot=${it.slot} pkg=${it.pkg} user=${it.userId} running=${isRunning(ctx, it.slot)}" }, null)
            "com.vspace.LAUNCH" -> {
                val inst = reg.get(slot) ?: return setResult(404, "no slot", null)
                VAMS.launch(inst.pkg, inst.userId, inst.slot) // Android 10+: có thể bị chặn nếu Host không ở foreground
                setResult(200, "launched", null)
            }
            "com.vspace.STOP" -> {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                am.runningAppProcesses?.firstOrNull { it.processName.endsWith(":p$slot") }
                    ?.let { android.os.Process.killProcess(it.pid) }
                setResult(200, "stopped", null)
            }
            else -> setResult(400, "unknown action", null)
        }
    }

    private fun isRunning(ctx: Context, slot: Int): Boolean =
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
            .runningAppProcesses?.any { it.processName.endsWith(":p$slot") } == true
}
