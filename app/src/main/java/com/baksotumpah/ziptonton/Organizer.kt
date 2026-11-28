package com.baksotumpah.ziptonton

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/** Satu file video di folder sumber. */
class SrcFile(val uri: Uri, val name: String, val size: Long)

/** Satu episode yang akan masuk ZIP. */
class PlanItem(val src: SrcFile, val entryName: String, val season: Int?, val episode: Int, val quality: String?, val rank: Int = 0)

/** Satu film/serial (satu musim) = satu ZIP. */
class Group(val title: String, val season: Int?, val items: List<PlanItem>, val dropped: List<PlanItem> = emptyList()) {
    var selected = true
    val zipName: String get() = Organizer.safeName(if (season != null) "$title S${Organizer.pad(season)}" else title) + ".zip"
    val totalSize: Long get() = items.sumOf { it.src.size }

    /** True kalau ada episode tanpa tag [Indonesian] (subtitle belum ada): ZIP-nya masuk ke ZipTonton/<judul>/. */
    val needsSubtitles: Boolean get() = items.any { !Subtitles.hasHardTag(it.entryName) }

    /** Nama subfolder untuk film yang belum bersubtitle. */
    val folderName: String get() = Organizer.safeName(title).ifEmpty { "Film" }

    /** Nomor episode yang tidak ada di antara yang terkecil dan terbesar (mis. E11 hilang). */
    val missing: List<Int>
        get() {
            val eps = items.map { it.episode }.toSet()
            val hi = eps.maxOrNull() ?: return emptyList()
            return (1..hi).filter { it !in eps }
        }
    val hasDuplicates: Boolean get() = items.map { it.episode }.toSet().size != items.size
}

class Plan(val groups: List<Group>, val skipped: List<SrcFile>)

class RunResult(val zipsMade: Int, val originalsDeleted: Int, val failures: List<String>, val cancelled: Boolean)

object Organizer {

    private val SE = Regex("""[Ss](\d{1,2})[ ._-]?[Ee](\d{1,3})""")
    private val EP = Regex("""(?:^|[ ._-])(?:[Ee][Pp]?|[Ee]pisode)[ ._-]?(\d{1,3})(?=[ ._-]|$)""")
    private val QUALITY = Regex("""\d{3,4}[pP]|4[kK]""")
    private val SPLIT = Regex("""[_.\s]+""")

    fun pad(n: Int) = n.toString().padStart(2, '0')

    fun safeName(s: String) = s.replace(Regex("""[\\/:*?"<>|]"""), "").trim()

    private class Parsed(val title: String, val season: Int?, val episode: Int, val quality: String?, val tag: String?)

    private fun parse(fileName: String): Parsed? {
        val base = fileName.substringBeforeLast('.')
        val season: Int?
        val ep: Int
        val prefix: String
        val suffix: String
        val m = SE.find(base)
        if (m != null) {
            season = m.groupValues[1].toInt()
            ep = m.groupValues[2].toInt()
            prefix = base.substring(0, m.range.first)
            suffix = base.substring(m.range.last + 1)
        } else {
            val m2 = EP.find(base) ?: return null
            season = null
            ep = m2.groupValues[1].toInt()
            prefix = base.substring(0, m2.range.first)
            suffix = base.substring(m2.range.last + 1)
        }
        val tokens = prefix.split(SPLIT).filter { it.isNotEmpty() }.toMutableList()
        var quality: String? = null
        var tag: String? = null
        while (tokens.isNotEmpty()) {
            val t = tokens.last()
            if (QUALITY.matches(t)) { if (quality == null) quality = t.uppercase(); tokens.removeAt(tokens.size - 1) }
            else if (t.startsWith("[") || t.startsWith("(") || t.endsWith("]") || t.endsWith(")") || t == "-") {
                if (tag == null && t.startsWith("[") && t.endsWith("]")) tag = t   // mis. [Indonesian] = subtitle tertulis di video
                tokens.removeAt(tokens.size - 1)
            }
            else break
        }
        if (tokens.isEmpty()) return null
        if (quality == null) quality = QUALITY.find(suffix)?.value?.uppercase()
        return Parsed(tokens.joinToString(" "), season, ep, quality, tag)
    }

    /** Kelompokkan file video per judul + musim berdasarkan nama file. File yang polanya tidak dikenali dilewati. */
    private fun rankOf(q: String?): Int {
        if (q == null) return 0
        val n = Regex("""\d+""").find(q)?.value?.toIntOrNull() ?: return 0
        return if (q.endsWith("K", ignoreCase = true)) n * 540 else n   // 4K = 2160
    }

    /**
     * Kelompokkan file. Kalau [keepBest] aktif, untuk episode ganda hanya file dengan resolusi tertinggi
     * (lalu ukuran terbesar) yang dimasukkan; sisanya dilewati dan tidak disentuh.
     */
    fun plan(files: List<SrcFile>, keepBest: Boolean = false): Plan {
        val byKey = LinkedHashMap<String, MutableList<Pair<SrcFile, Parsed>>>()
        val skipped = ArrayList<SrcFile>()
        for (f in files) {
            val p = parse(f.name)
            if (p == null) { skipped += f; continue }
            byKey.getOrPut(p.title.lowercase() + "|" + (p.season ?: -1)) { ArrayList() } += f to p
        }
        val groups = byKey.values.map { list ->
            val title = list.first().second.title
            val season = list.first().second.season
            val used = HashMap<String, Int>()
            val sorted = list.sortedWith(compareBy({ it.second.episode }, { it.first.name }))
            val droppedPairs = ArrayList<Pair<SrcFile, Parsed>>()
            val chosen: List<Pair<SrcFile, Parsed>> = if (!keepBest) sorted else {
                val best = LinkedHashMap<Int, Pair<SrcFile, Parsed>>()
                for (c in sorted) {
                    val cur = best[c.second.episode]
                    if (cur == null) best[c.second.episode] = c
                    else {
                        val better = rankOf(c.second.quality) > rankOf(cur.second.quality) ||
                            (rankOf(c.second.quality) == rankOf(cur.second.quality) && c.first.size > cur.first.size)
                        if (better) { droppedPairs += cur; best[c.second.episode] = c } else droppedPairs += c
                    }
                }
                best.values.toList()
            }
            val items = chosen.map { (f, p) ->
                val ext = f.name.substringAfterLast('.', "mp4").lowercase()
                var name = (if (season != null) "$title S${pad(season)}E${pad(p.episode)}" else "$title E${pad(p.episode)}") +
                    (if (p.quality != null) " ${p.quality}" else "") +
                    (if (p.tag != null) " ${p.tag}" else "")
                val n = (used[name] ?: 0) + 1
                used[name] = n
                if (n > 1) name += " ($n)"
                PlanItem(f, safeName("$name.$ext"), season, p.episode, p.quality, rankOf(p.quality))
            }
            val dropped = droppedPairs.map { (f, p) -> PlanItem(f, f.name, season, p.episode, p.quality, rankOf(p.quality)) }
            Group(title, season, items, dropped)
        }.sortedWith { a, b -> ZipIndex.naturalCompare(a.zipName, b.zipName) }
        return Plan(groups, skipped)
    }

    /** Video yang langsung ada di folder biasa (butuh izin akses file). */
    fun listVideosInDir(dir: File): List<SrcFile> =
        (dir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.extension.lowercase() in ZipIndex.VIDEO_EXT }
            .sortedBy { it.name.lowercase() }
            .map { SrcFile(Uri.fromFile(it), it.name, it.length()) }

    /** Hapus file sumber (file biasa atau dokumen SAF). File biasa juga dikabarkan ke galeri supaya thumbnail lamanya hilang. */
    private fun deleteSource(context: Context, uri: Uri): Boolean {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: return false)
            val ok = f.delete()
            if (ok) try { android.media.MediaScannerConnection.scanFile(context, arrayOf(f.absolutePath), null, null) } catch (_: Exception) {}
            return ok
        }
        return try { DocumentsContract.deleteDocument(context.contentResolver, uri) } catch (_: Exception) { false }
    }

    /** Video yang langsung ada di folder (tidak masuk subfolder). */
    fun listVideos(context: Context, tree: Uri): List<SrcFile> {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId)
        val out = ArrayList<SrcFile>()
        context.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                if (name.substringAfterLast('.', "").lowercase() !in ZipIndex.VIDEO_EXT) continue
                out += SrcFile(DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)), name, c.getLong(3))
            }
        }
        return out
    }

    interface Listener {
        fun onGroup(index: Int, total: Int, group: Group)
        fun onProgress(file: String, fileDone: Long, fileSize: Long, doneAll: Long, totalAll: Long)
        fun onStatus(text: String)
        fun cancelled(): Boolean
    }

    /**
     * Buat satu ZIP per grup langsung di [outDir] (folder ZipTonton), jadi langsung terbaca di aplikasi.
     * File asli (di folder sumber) baru dihapus setelah ZIP selesai, diberi nama final,
     * dan diperiksa ulang (jumlah file, ukuran, dan CRC32 dibaca ulang dari ZIP).
     * Kalau ada langkah yang gagal atau dibatalkan, file asli tidak disentuh.
     */
    private class Journal(val end: Long, val entries: List<ZipWriter.Entry>)

    private fun writeJournal(f: File, entries: List<ZipWriter.Entry>, end: Long) {
        val arr = org.json.JSONArray()
        for (e in entries) arr.put(org.json.JSONObject().put("n", e.name).put("s", e.size).put("c", e.crc).put("o", e.offset))
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(org.json.JSONObject().put("v", 1).put("end", end).put("entries", arr).toString())
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun readJournal(f: File): Journal? = try {
        val o = org.json.JSONObject(f.readText())
        val a = o.getJSONArray("entries")
        Journal(o.getLong("end"), (0 until a.length()).map {
            val e = a.getJSONObject(it)
            ZipWriter.Entry(e.getString("n"), e.getLong("s"), e.getLong("c"), e.getLong("o"))
        })
    } catch (_: Exception) { null }

    /**
     * Buat satu ZIP per grup di [outDir]. Kalau terputus atau dibatalkan, file sementara (.part) dan
     * catatannya disimpan, dan proses berikutnya melanjutkan dari file terakhir yang selesai.
     * File asli baru dihapus setelah ZIP selesai, diberi nama final, dan lolos pemeriksaan ulang.
     */
    fun run(context: Context, groups: List<Group>, outDir: File, deleteOriginals: Boolean, l: Listener): RunResult {
        val cr = context.contentResolver
        val failures = ArrayList<String>()
        var made = 0
        var deleted = 0
        val total = groups.sumOf { it.totalSize }
        var done = 0L

        for ((gi, g) in groups.withIndex()) {
            if (l.cancelled()) return RunResult(made, deleted, failures, true)
            l.onGroup(gi + 1, groups.size, g)
            val groupStart = done
            var partFile: File? = null
            var journalFile: File? = null
            var keepPart = true
            try {
                // Film yang belum bersubtitle masuk ke folder sendiri (ZipTonton/<judul>/) supaya subtitle bisa ditambah manual
                val dir = if (g.needsSubtitles) File(outDir, g.folderName) else outDir
                if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IllegalStateException("Tidak bisa membuat folder ${dir.name}")

                var zipName = g.zipName
                var k = 2
                while (File(dir, zipName).exists()) { zipName = g.zipName.removeSuffix(".zip") + " ($k).zip"; k++ }

                val pf = File(dir, "$zipName.part")
                val jf = File(dir, "$zipName.part.json")
                partFile = pf
                journalFile = jf

                // Sisa kerja sebelumnya dipakai lagi kalau masih cocok dengan rencana sekarang
                var resumed: List<ZipWriter.Entry> = emptyList()
                var resumeEnd = 0L
                val old = if (pf.exists() && jf.exists()) readJournal(jf) else null
                if (old != null && old.entries.size <= g.items.size && pf.length() >= old.end &&
                    old.entries.indices.all { old.entries[it].name == g.items[it].entryName && old.entries[it].size == g.items[it].src.size }) {
                    resumed = old.entries
                    resumeEnd = old.end
                } else { pf.delete(); jf.delete() }

                val written = ArrayList<ZipWriter.Entry>(resumed)
                RandomAccessFile(pf, "rw").use { raf ->
                    raf.setLength(resumeEnd)
                    val ch = raf.channel
                    val w = ZipWriter(ch)
                    w.resumeFrom(resumed, resumeEnd)
                    for ((idx, pi) in g.items.withIndex()) {
                        if (idx < resumed.size) { done += pi.src.size; continue }   // sudah selesai di percobaan sebelumnya
                        val input = cr.openInputStream(pi.src.uri) ?: throw IllegalStateException("Tidak bisa membaca ${pi.src.name}")
                        var fileDone = 0L
                        val e = input.use { ins ->
                            w.add(pi.entryName, pi.src.size, ins, { n ->
                                fileDone += n; done += n
                                l.onProgress(pi.src.name, fileDone, pi.src.size, done, total)
                            }, { l.cancelled() })
                        }
                        if (e == null) throw CancelledException()   // dibatalkan
                        written += e
                        ch.force(false)
                        writeJournal(jf, written, w.position)
                    }
                    w.finish()
                    ch.force(true)
                }

                l.onStatus("verify")
                if (!verify(pf, written, l)) { keepPart = false; throw IllegalStateException("Pemeriksaan ZIP gagal") }

                if (!pf.renameTo(File(dir, zipName))) { keepPart = false; throw IllegalStateException("Tidak bisa memberi nama akhir pada ZIP") }
                jf.delete()
                partFile = null
                made++

                if (deleteOriginals) {
                    for (pi in g.items) {
                        if (deleteSource(context, pi.src.uri)) deleted++ else failures += "Gagal menghapus ${pi.src.name}"
                    }
                }
            } catch (_: CancelledException) {
                return RunResult(made, deleted, failures, true)   // .part + catatan disimpan untuk dilanjutkan
            } catch (e: Exception) {
                if (!keepPart) { partFile?.delete(); journalFile?.delete() }
                failures += "${g.zipName}: ${e.message ?: e.javaClass.simpleName} (file asli tidak diubah)"
                done = groupStart + g.totalSize
            }
        }
        return RunResult(made, deleted, failures, false)
    }

    private class CancelledException : Exception()

    /** Baca ulang ZIP yang baru ditulis: daftar isi, ukuran, dan CRC32 setiap file harus sama. */
    private fun verify(zip: File, expected: List<ZipWriter.Entry>, l: Listener): Boolean {
        FileInputStream(zip).channel.use { ch ->
            val items = ZipIndex.list(ch)
            if (items.size != expected.size) return false
            val byName = items.associateBy { it.name }
            val buf = ByteBuffer.allocate(256 * 1024)
            for (e in expected) {
                if (l.cancelled()) return false
                val z = byName[e.name] ?: return false
                if (z.method != 0 || z.size != e.size || z.compressedSize != e.size) return false
                val lh = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
                ZipIndex.readFully(ch, lh, z.localHeaderOffset)
                if (lh.getInt(0) != ZipIndex.SIG_LOC) return false
                val nl = lh.getShort(26).toInt() and 0xffff
                val el = lh.getShort(28).toInt() and 0xffff
                var p = z.localHeaderOffset + 30 + nl + el
                var left = e.size
                val crc = CRC32()
                while (left > 0) {
                    buf.clear()
                    buf.limit(minOf(buf.capacity().toLong(), left).toInt())
                    ZipIndex.readFully(ch, buf, p)
                    crc.update(buf.array(), 0, buf.limit())
                    p += buf.limit()
                    left -= buf.limit()
                }
                if (crc.value != e.crc) return false
            }
            return true
        }
    }
}
