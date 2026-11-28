package com.baksotumpah.ziptonton

import android.content.Context
import android.os.SystemClock
import java.io.File

/** Cadangan otomatis progres dan pengaturan ke ZipTonton/ZipTonton-backup.json (aman dari pasang ulang aplikasi). */
object AutoBackup {
    private const val NAME = "ZipTonton-backup.json"
    private var lastSave = 0L

    fun file(): File = File(StorageAccess.dir(), NAME)

    /** Simpan paling sering tiap 30 detik, dan tidak menyimpan data kosong (supaya cadangan lama tidak tertimpa). */
    fun save(ctx: Context, store: Store, force: Boolean = false) {
        if (!StorageAccess.hasAccess(ctx) || !store.hasProgress()) return
        val dir = StorageAccess.dir()
        if (!dir.isDirectory) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastSave < 30_000) return
        lastSave = now
        try {
            val tmp = File(dir, "$NAME.tmp")
            tmp.writeText(store.exportBackup())
            val f = file()
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (_: Exception) {}
    }

    fun readText(): String? = try { file().takeIf { it.isFile && it.length() < 5_000_000 }?.readText() } catch (_: Exception) { null }
}
