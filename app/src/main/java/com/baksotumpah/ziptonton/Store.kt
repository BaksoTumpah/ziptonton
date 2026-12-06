package com.baksotumpah.ziptonton

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class Progress(val positionMs: Long, val durationMs: Long, val finished: Boolean) {
    val fraction: Float
        get() = if (finished) 1f else if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val started: Boolean get() = finished || positionMs > 0
}

/**
 * Menyimpan folder pilihan, menit terakhir tiap part, dan tontonan terakhir.
 * Progres dikunci memakai NAMA file ZIP di dalam folder (bukan alamat file),
 * jadi tetap aman walau folder dipilih ulang.
 */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("ziptonton", Context.MODE_PRIVATE)

    var folderUri: String?
        get() = prefs.getString("folder", null)
        set(v) { prefs.edit().putString("folder", v).apply() }

    private fun key(film: String, entry: String) = "p|$film|$entry"

    fun progress(film: String, entry: String): Progress? {
        val s = prefs.getString(key(film, entry), null) ?: return null
        val o = JSONObject(s)
        return Progress(o.optLong("pos"), o.optLong("dur"), o.optBoolean("done"))
    }

    fun saveProgress(film: String, entry: String, posMs: Long, durMs: Long) {
        // Sisa kurang dari 15 detik dianggap selesai.
        val done = durMs > 0 && posMs >= durMs - 15_000
        val o = JSONObject().put("pos", if (done) 0 else posMs).put("dur", durMs).put("done", done)
        prefs.edit()
            .putString(key(film, entry), o.toString())
            .putString("last_film", film)
            .putString("last_entry", entry)
            .apply()
    }

    fun markFinished(film: String, entry: String, durMs: Long) {
        val o = JSONObject().put("pos", 0).put("dur", durMs).put("done", true)
        prefs.edit().putString(key(film, entry), o.toString()).apply()
    }

    fun resetFilm(film: String) {
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith("p|$film|") }.forEach { e.remove(it) }
        if (prefs.getString("last_film", null) == film) e.remove("last_film").remove("last_entry")
        e.apply()
    }

    // ---- Urutan part manual (diatur user lewat tarik-geser di halaman film) ----

    private fun orderKey(film: String) = "o|$film"

    fun saveOrder(film: String, names: List<String>) {
        prefs.edit().putString(orderKey(film), JSONArray(names).toString()).apply()
    }

    fun clearOrder(film: String) {
        prefs.edit().remove(orderKey(film)).apply()
    }

    fun hasOrder(film: String) = prefs.contains(orderKey(film))

    /** Terapkan urutan manual; part yang belum tercatat ditaruh di belakang sesuai urutan alami. */
    fun applyOrder(film: String, items: List<ZipItem>): List<ZipItem> {
        val s = prefs.getString(orderKey(film), null) ?: return items
        val saved = try {
            JSONArray(s).let { a -> (0 until a.length()).map { a.getString(it) } }
        } catch (_: Exception) { return items }
        val byName = items.associateBy { it.name }
        val head = saved.mapNotNull { byName[it] }
        val rest = items.filter { it.name !in saved }
        return head + rest
    }

    fun markUnwatched(film: String, entry: String) {
        prefs.edit().remove(key(film, entry)).apply()
    }

    // ---- Kecepatan putar per film ----

    fun speed(film: String): Float = prefs.getString("s|$film", null)?.toFloatOrNull() ?: 1f

    fun setSpeed(film: String, v: Float) {
        prefs.edit().putString("s|$film", v.toString()).apply()
    }

    // ---- Nama tampilan part yang diubah user (hanya di aplikasi; file di dalam ZIP tidak diubah) ----

    private fun aliasKey(film: String, entry: String) = "n|$film|$entry"

    fun displayName(film: String, entry: String): String =
        prefs.getString(aliasKey(film, entry), null)?.takeIf { it.isNotBlank() } ?: Fmt.stripExt(entry)

    fun hasAlias(film: String, entry: String) = prefs.contains(aliasKey(film, entry))

    fun setAlias(film: String, entry: String, name: String?) {
        val clean = name?.replace("\n", " ")?.trim()?.take(120)
        prefs.edit().apply { if (clean.isNullOrEmpty()) remove(aliasKey(film, entry)) else putString(aliasKey(film, entry), clean) }.apply()
    }

    // ---- Trek audio / subtitle di dalam video per film (kind: "a" audio, "t" subtitle tertanam) ----

    fun trackPref(film: String, kind: String): String? = prefs.getString("t|$film|$kind", null)

    fun setTrackPref(film: String, kind: String, v: String?) {
        prefs.edit().apply { if (v.isNullOrEmpty()) remove("t|$film|$kind") else putString("t|$film|$kind", v) }.apply()
    }

    // ---- Ukuran (sp) dan posisi (0 rendah, 1 tengah, 2 tinggi) teks subtitle; null = bawaan ----

    fun subSize(): Float? = prefs.getString("sub_size", null)?.toFloatOrNull()
    fun setSubSize(v: Float) { prefs.edit().putString("sub_size", v.toString()).apply() }
    fun subPos(): Int? = prefs.getString("sub_pos", null)?.toIntOrNull()
    fun setSubPos(v: Int) { prefs.edit().putString("sub_pos", v.toString()).apply() }

    // ---- Pilihan subtitle per film: "off" atau label track (mis. "Indonesia"); null = belum memilih ----

    fun subPref(film: String): String? = prefs.getString("c|$film", null)

    fun setSubPref(film: String, v: String?) {
        prefs.edit().apply {
            if (v.isNullOrEmpty()) remove("c|$film") else { putString("c|$film", v); putString("last_sub", v) }   // juga jadi pilihan film terakhir ditonton
        }.apply()
    }

    /** Pilihan subtitle film terakhir ditonton; dipakai untuk film yang belum punya pilihan sendiri. */
    fun lastSubPref(): String? = prefs.getString("last_sub", null)

    // ---- Ukuran video (Fit/Zoom/Isi) per film, dan yang terakhir dipakai ----

    fun fitMode(film: String): Int? =
        prefs.getString("f|$film", null)?.toIntOrNull() ?: prefs.getString("last_fit", null)?.toIntOrNull()

    fun setFitMode(film: String, v: Int) {
        prefs.edit().putString("f|$film", v.toString()).putString("last_fit", v.toString()).apply()
    }

    // ---- Volume dan kecerahan terakhir di pemutar (0..1) ----

    fun lastVolume(): Float? = prefs.getString("last_vol", null)?.toFloatOrNull()
    fun setLastVolume(v: Float) { prefs.edit().putString("last_vol", v.toString()).apply() }

    fun lastBrightness(): Float? = prefs.getString("last_bright", null)?.toFloatOrNull()
    fun setLastBrightness(v: Float) { prefs.edit().putString("last_bright", v.toString()).apply() }

    // ---- Pergeseran waktu subtitle (ms): positif = subtitle diperlambat, negatif = dipercepat.
    //      Disimpan per part; part yang belum pernah diatur memakai pengaturan terakhir film itu. ----

    fun subOffset(film: String, entry: String): Long =
        prefs.getString("d|$film|$entry", null)?.toLongOrNull()
            ?: prefs.getString("d|$film", null)?.toLongOrNull() ?: 0L

    fun setSubOffset(film: String, entry: String, ms: Long) {
        prefs.edit().putString("d|$film|$entry", ms.toString()).putString("d|$film", ms.toString()).apply()
    }

    // ---- Penanda intro per film (berlaku untuk semua part film itu), -1 = belum diatur ----

    fun introStart(film: String): Long = introPair(film).first
    fun introEnd(film: String): Long = introPair(film).second

    private fun introPair(film: String): Pair<Long, Long> {
        val p = prefs.getString("i|$film", null)?.split(",") ?: return -1L to -1L
        return (p.getOrNull(0)?.toLongOrNull() ?: -1L) to (p.getOrNull(1)?.toLongOrNull() ?: -1L)
    }

    fun setIntroStart(film: String, ms: Long) {
        prefs.edit().putString("i|$film", "$ms,${introEnd(film)}").apply()
    }

    fun setIntroEnd(film: String, ms: Long) {
        prefs.edit().putString("i|$film", "${introStart(film)},$ms").apply()
    }

    fun clearIntro(film: String) {
        prefs.edit().remove("i|$film").apply()
    }

    // ---- Sembunyikan part yang sudah ditonton (per film) ----

    fun hideWatched(film: String) = prefs.getString("h|$film", null) == "1"

    fun setHideWatched(film: String, v: Boolean) {
        prefs.edit().apply { if (v) putString("h|$film", "1") else remove("h|$film") }.apply()
    }

    /** Pindahkan semua data satu film (progres, urutan, nama, kecepatan, subtitle, intro) ke kunci baru, mis. saat ZIP dipindah folder. */
    fun renameFilm(old: String, new: String) {
        val e = prefs.edit()
        val prefixes = listOf("p|", "o|", "s|", "n|", "c|", "d|", "i|", "h|", "f|", "t|")
        for ((k, v) in prefs.all) {
            val pre = prefixes.firstOrNull { k.startsWith(it) } ?: continue
            val rest = k.substring(pre.length)
            if (rest != old && !rest.startsWith("$old|")) continue
            val nk = pre + new + rest.substring(old.length)
            e.remove(k)
            when (v) {
                is String -> e.putString(nk, v)
                is Int -> e.putInt(nk, v)
                is Long -> e.putLong(nk, v)
                is Float -> e.putFloat(nk, v)
                is Boolean -> e.putBoolean(nk, v)
            }
        }
        if (prefs.getString("last_film", null) == old) e.putString("last_film", new)
        e.apply()
    }

    fun hasProgress(): Boolean = prefs.all.keys.any { it.startsWith("p|") }

    /** Hapus semua data satu film (mis. setelah ZIP-nya dihapus). */
    fun forgetFilm(film: String) {
        val e = prefs.edit()
        val prefixes = listOf("p|", "o|", "s|", "n|", "c|", "d|", "i|", "h|", "f|", "t|")
        for (k in prefs.all.keys) {
            val pre = prefixes.firstOrNull { k.startsWith(it) } ?: continue
            val rest = k.substring(pre.length)
            if (rest == film || rest.startsWith("$film|")) e.remove(k)
        }
        if (prefs.getString("last_film", null) == film) { e.remove("last_film"); e.remove("last_entry") }
        e.apply()
    }

    // ---- Pengingat folder MovieBox ----
    fun autoWatch(): Boolean = prefs.getString("auto_watch", "1") == "1"
    fun setAutoWatch(v: Boolean) { prefs.edit().putString("auto_watch", if (v) "1" else "0").apply() }
    fun lastWatchFp(): String? = prefs.getString("watch_fp", null)
    fun setLastWatchFp(v: String) { prefs.edit().putString("watch_fp", v).apply() }

    // ---- Cadangan & pemulihan ----

    private val backupPrefixes = listOf("p|", "o|", "s|", "i|", "h|", "c|", "d|", "n|", "f|", "t|")
    private val backupKeys = setOf("last_film", "last_entry", "sub_size", "sub_pos")
    private fun backupable(k: String) = k in backupKeys || backupPrefixes.any { k.startsWith(it) }

    /** Semua progres, urutan part, kecepatan, penanda intro. Folder tidak ikut (izin folder tidak bisa dipindah). */
    fun exportBackup(): String {
        val data = JSONObject()
        prefs.all.forEach { (k, v) -> if (v is String && backupable(k)) data.put(k, v) }
        return JSONObject().put("app", "ziptonton").put("version", 1)
            .put("time", System.currentTimeMillis()).put("data", data).toString(2)
    }

    /** Mengembalikan jumlah entri yang dipulihkan, atau -1 kalau file bukan cadangan ZipTonton. */
    fun importBackup(json: String): Int {
        val o = try { JSONObject(json) } catch (_: Exception) { return -1 }
        if (o.optString("app") != "ziptonton") return -1
        val d = o.optJSONObject("data") ?: return -1
        val e = prefs.edit()
        var n = 0
        for (k in d.keys()) {
            if (!backupable(k)) continue
            val v = d.opt(k) as? String ?: continue
            e.putString(k, v); n++
        }
        e.apply()
        return n
    }

    /** Pasangan (kunci film, nama part) yang terakhir ditonton. */
    fun lastWatched(): Pair<String, String>? {
        val f = prefs.getString("last_film", null) ?: return null
        val e = prefs.getString("last_entry", null) ?: return null
        return f to e
    }

    /** Part terakhir yang ditonton di film tertentu (untuk tombol "Lanjutkan" di halaman film). */
    fun lastPartOf(film: String, entries: List<String>): String? {
        lastWatched()?.let { if (it.first == film && it.second in entries) return it.second }
        return entries.firstOrNull { val p = progress(film, it); p != null && !p.finished && p.positionMs > 0 }
            ?: entries.firstOrNull { progress(film, it)?.finished != true }
    }
}

object Fmt {
    private val id = Locale("in", "ID")

    fun time(ms: Long): String {
        val t = ms / 1000
        val h = t / 3600; val m = (t % 3600) / 60; val s = t % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    /** Ukuran dengan koma desimal ala Indonesia: 4,20 GB */
    fun size(b: Long): String = when {
        b >= 1L shl 30 -> String.format(id, "%.2f GB", b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> String.format(id, "%.0f MB", b / (1L shl 20).toDouble())
        else -> String.format(id, "%d KB", b / 1024)
    }

    fun remaining(posMs: Long, durMs: Long): String {
        val min = ((durMs - posMs).coerceAtLeast(0) + 59_999) / 60_000
        return if (min >= 60) "Sisa ${min / 60} jam ${min % 60} menit" else "Sisa $min menit"
    }

    /** "Film Contoh - Part 2.mp4" -> "Film Contoh - Part 2" */
    fun stripExt(name: String) = name.substringAfterLast('/').substringBeforeLast('.')
}
