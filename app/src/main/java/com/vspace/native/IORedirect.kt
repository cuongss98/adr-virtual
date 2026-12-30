package com.vspace.native

import java.io.File

object IORedirect {
    init { System.loadLibrary("vspace_native") }

    @JvmStatic private external fun nativeInstall(rules: Array<String>): Boolean

    /** Gọi trong stub process, trước khi code Guest chạy. */
    fun install(hostPkg: String, guestPkg: String, userId: Int): Boolean {
        val root = "/data/user/0/$hostPkg/virtual/user_$userId/$guestPkg"
        File("$root/files").mkdirs(); File("$root/cache").mkdirs()
        File("$root/databases").mkdirs(); File("$root/shared_prefs").mkdirs()
        val rules = arrayOf(
            "/data/user/0/$guestPkg", root,
            "/data/data/$guestPkg", root,
            "/data/user_de/0/$guestPkg", "$root/de",
            "/storage/emulated/0/Android/data/$guestPkg", "$root/external"
        )
        return nativeInstall(rules)
    }
}
