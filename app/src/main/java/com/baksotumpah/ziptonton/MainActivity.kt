package com.baksotumpah.ziptonton

import android.Manifest
import android.content.Intent
import android.provider.Settings
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.widget.PopupMenu
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var store: Store
    private lateinit var onboarding: View
    private lateinit var refresh: SwipeRefreshLayout
    private val adapter = LibraryAdapter()
    private val io = Executors.newSingleThreadExecutor()
    private var films = listOf<Film>()
    private var scanning = false

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) setFolder(uri)
    }

    private val createBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) io.execute {
            val ok = try {
                contentResolver.openOutputStream(uri)?.use { it.write(store.exportBackup().toByteArray()) } != null
            } catch (_: Exception) { false }
            runOnUiThread { Toast.makeText(this, if (ok) R.string.backup_done else R.string.backup_failed, Toast.LENGTH_SHORT).show() }
        }
    }

    private val openBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) confirmRestore(uri)
    }

    private fun confirmRestore(uri: Uri) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.restore_title)
            .setMessage(R.string.restore_msg)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.restore_ok) { _, _ ->
                io.execute {
                    val n = try {
                        val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        if (text == null || text.length > 5_000_000) -1 else store.importBackup(text)
                    } catch (_: Exception) { -1 }
                    runOnUiThread {
                        val msg = if (n < 0) getString(R.string.restore_invalid) else getString(R.string.restore_done, n)
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        if (n >= 0) adapter.rebuild()
                    }
                }
            }
            .show()
    }

    private var awaitingStorage = false
    private var askedStorage = false
    private var autoSetupFailed = false   // cegah pengulangan kalau folder ZipTonton tidak bisa dibaca

    private val storagePerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (StorageAccess.hasAccess(this)) useZipTontonFolder()
    }

    /** Minta izin akses file (Android 11+: layar pengaturan; Android 10 ke bawah: dialog izin biasa). */
    private fun requestStorage() {
        val i = StorageAccess.settingsIntent(this)
        if (i != null) {
            awaitingStorage = true
            try { startActivity(i) } catch (_: Exception) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Exception) {}
            }
        } else {
            storagePerms.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
    }

    private fun showStoragePrompt() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.storage_title)
            .setMessage(R.string.storage_msg)
            .setNegativeButton(R.string.storage_later, null)
            .setPositiveButton(R.string.storage_allow) { _, _ -> requestStorage() }
            .show()
    }

    /** Pakai folder ZipTonton di penyimpanan perangkat sebagai folder film: sudah ada -> dipakai, belum -> dibuat. */
    private fun useZipTontonFolder(): Boolean {
        if (!StorageAccess.hasAccess(this)) { requestStorage(); return false }
        val d = StorageAccess.ensureDir()
        if (d == null) { Toast.makeText(this, R.string.storage_failed, Toast.LENGTH_LONG).show(); return false }
        store.folderUri?.let { old ->
            if (Uri.parse(old).scheme != "file") {
                try { contentResolver.releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            }
        }
        store.folderUri = Uri.fromFile(d).toString()
        films = emptyList()
        onResume()
        return true
    }

    /** Pindahkan ZIP lama yang belum bersubtitle ke ZipTonton/<judul>/ (setelah konfirmasi). */
    private fun tidyOldZips() {
        if (!StorageAccess.hasAccess(this)) { requestStorage(); return }
        val root = StorageAccess.dir()
        if (!root.isDirectory) { Toast.makeText(this, R.string.tidy_none, Toast.LENGTH_SHORT).show(); return }
        Toast.makeText(this, R.string.tidy_checking, Toast.LENGTH_SHORT).show()
        io.execute {
            val moves = try { Tidy.plan(this, root) } catch (_: Exception) { emptyList() }
            runOnUiThread {
                if (moves.isEmpty()) {
                    Toast.makeText(this, R.string.tidy_none, Toast.LENGTH_LONG).show()
                } else {
                    val preview = moves.take(6).joinToString("\n") { it.from.name + " → " + it.folder + "/" } +
                        if (moves.size > 6) "\n…" else ""
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.tidy_title)
                        .setMessage(getString(R.string.tidy_msg, moves.size, preview))
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.tidy_do) { _, _ ->
                            io.execute {
                                val (n, problems) = Tidy.apply(root, moves, store)
                                runOnUiThread {
                                    var msg = getString(R.string.tidy_done, n)
                                    if (problems.isNotEmpty()) msg += ". " + getString(R.string.tidy_problems, problems.size)
                                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                                    films = emptyList()
                                    onResume()
                                }
                            }
                        }
                        .show()
                }
            }
        }
    }

    // ---- Cadangan otomatis, pengingat folder MovieBox, hapus film tamat ----

    private var restoreAsked = false
    private var watchChecked = false

    override fun onStop() {
        super.onStop()
        io.execute { AutoBackup.save(applicationContext, store) }
    }

    /** Baru pasang / data kosong dan ada cadangan di folder ZipTonton: tawarkan memulihkan. */
    private fun checkRestore() {
        if (restoreAsked || !StorageAccess.hasAccess(this)) return
        restoreAsked = true
        if (store.hasProgress()) return
        io.execute {
            val text = AutoBackup.readText() ?: return@execute
            runOnUiThread {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.bk_title)
                    .setMessage(R.string.bk_msg)
                    .setNegativeButton(R.string.bk_ignore, null)
                    .setPositiveButton(R.string.bk_restore) { _, _ ->
                        val n = store.importBackup(text)
                        Toast.makeText(this, if (n < 0) getString(R.string.restore_invalid) else getString(R.string.restore_done, n), Toast.LENGTH_LONG).show()
                        films = emptyList()
                        onResume()
                    }
                    .show()
            }
        }
    }

    /** Ada film baru di DCIM/MovieBox? Tawarkan merapikan (sekali per perubahan isi folder). */
    private fun checkMovieBox() {
        if (watchChecked || !store.autoWatch() || !StorageAccess.hasAccess(this)) return
        watchChecked = true
        io.execute {
            val dcim = File(Environment.getExternalStorageDirectory(), "DCIM")
            val dir = dcim.listFiles()?.firstOrNull { it.isDirectory && it.name.equals("moviebox", ignoreCase = true) } ?: return@execute
            val files = Organizer.listVideosInDir(dir)
            val plan = Organizer.plan(files, false)
            if (plan.groups.isEmpty()) return@execute
            val fp = "${files.size}|${files.sumOf { it.size }}"
            if (fp == store.lastWatchFp()) return@execute
            runOnUiThread {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.watch_title)
                    .setMessage(getString(R.string.watch_msg, plan.groups.sumOf { it.items.size }, plan.groups.map { it.title.lowercase() }.toSet().size, dir.name))
                    .setNegativeButton(R.string.watch_later) { _, _ -> store.setLastWatchFp(fp) }
                    .setNeutralButton(R.string.watch_never) { _, _ -> store.setAutoWatch(false) }
                    .setPositiveButton(R.string.watch_go) { _, _ ->
                        store.setLastWatchFp(fp)
                        startActivity(Intent(this, OrganizeActivity::class.java).putExtra(OrganizeActivity.EXTRA_SOURCE_DIR, dir.absolutePath))
                    }
                    .show()
            }
        }
    }

    /** Daftar film yang semua partnya sudah ditonton sampai habis, dengan pilihan menghapusnya untuk membebaskan ruang. */
    private fun deleteFinished() {
        val done = films.filter { f -> f.videos.isNotEmpty() && f.videos.all { store.progress(f.key, it.name)?.finished == true } }
        if (done.isEmpty()) { Toast.makeText(this, R.string.fin_none, Toast.LENGTH_LONG).show(); return }
        val labels = done.map { it.title + " — " + Fmt.size(it.size) }.toTypedArray()
        val checked = BooleanArray(done.size) { true }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fin_title)
            .setMultiChoiceItems(labels, checked) { _, i, c -> checked[i] = c }
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.fin_delete) { _, _ ->
                val sel = done.filterIndexed { i, _ -> checked[i] }
                if (sel.isNotEmpty()) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.fin_confirm_title)
                        .setMessage(getString(R.string.fin_confirm_msg, sel.size, Fmt.size(sel.sumOf { it.size })))
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.fin_delete) { _, _ -> performDelete(sel) }
                        .show()
                }
            }
            .show()
    }

    private fun performDelete(sel: List<Film>) {
        io.execute {
            var n = 0
            var freed = 0L
            val root = StorageAccess.dir()
            for (f in sel) {
                val ok = try {
                    if (f.uri.scheme == "file") {
                        val file = File(f.uri.path ?: "")
                        val deleted = file.delete()
                        val parent = file.parentFile
                        if (deleted && parent != null && parent != root && parent.list()?.isEmpty() == true) parent.delete()   // folder judul yang jadi kosong
                        deleted
                    } else DocumentsContract.deleteDocument(contentResolver, f.uri)
                } catch (_: Exception) { false }
                if (ok) { n++; freed += f.size; store.forgetFilm(f.key) }
            }
            runOnUiThread {
                Toast.makeText(this, getString(R.string.fin_done, n, Fmt.size(freed)), Toast.LENGTH_LONG).show()
                films = emptyList()
                onResume()
            }
        }
    }

    private fun showSettings(anchor: View) {
        val me = this
        PopupMenu(me, anchor).apply {
            menu.add(0, 0, 0, me.getString(R.string.menu_version, Updater.currentCode(me))).isEnabled = false
            menu.add(0, 1, 1, R.string.menu_check_update)
            menu.add(0, 2, 2, R.string.menu_backup)
            menu.add(0, 3, 3, R.string.menu_restore)
            menu.add(0, 4, 4, R.string.menu_organize)
            menu.add(0, 5, 5, R.string.menu_zt_folder)
            menu.add(0, 6, 6, R.string.menu_tidy)
            menu.add(0, 7, 7, R.string.menu_finished)
            menu.add(0, 8, 8, if (store.autoWatch()) R.string.menu_watch_off else R.string.menu_watch_on)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> Updater.checkNow(me)
                    2 -> createBackup.launch("ZipTonton-backup.json")
                    3 -> openBackup.launch(arrayOf("*/*"))
                    4 -> startActivity(Intent(me, OrganizeActivity::class.java))
                    5 -> useZipTontonFolder()
                    6 -> tidyOldZips()
                    7 -> deleteFinished()
                    8 -> store.setAutoWatch(!store.autoWatch())
                }
                true
            }
            show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = Store(this)

        onboarding = findViewById(R.id.onboarding)
        findViewById<View>(R.id.pickFolder).setOnClickListener { pickFolder.launch(null) }

        refresh = findViewById(R.id.refresh)
        refresh.setColorSchemeColors(ContextCompat.getColor(this, R.color.lamp))
        refresh.setProgressBackgroundColorSchemeColor(ContextCompat.getColor(this, R.color.surface_2))
        refresh.setOnRefreshListener { scan() }

        val grid = GridLayoutManager(this, 2)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (adapter.getItemViewType(position) == TYPE_FILM) 1 else 2
        }
        findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = grid
            adapter = this@MainActivity.adapter
        }
        Updater.checkOnLaunch(this)
    }

    override fun onResume() {
        super.onResume()
        Updater.resumePending(this)
        if (awaitingStorage && StorageAccess.hasAccess(this)) {
            awaitingStorage = false
            if (useZipTontonFolder()) return
        }
        if (store.folderUri == null) {
            // Pertama kali: kalau izin sudah ada, langsung pakai/buat folder ZipTonton; kalau belum, tawarkan sekali
            if (StorageAccess.hasAccess(this) && !autoSetupFailed) { if (useZipTontonFolder()) return }
            else if (!StorageAccess.hasAccess(this) && !askedStorage) { askedStorage = true; showStoragePrompt() }
        }
        if (StorageAccess.hasAccess(this)) {
            checkRestore()
            if (restoreAsked) checkMovieBox()
        }
        val folder = store.folderUri
        onboarding.visibility = if (folder == null) View.VISIBLE else View.GONE
        refresh.visibility = if (folder == null) View.GONE else View.VISIBLE
        if (folder != null) scan()
    }

    private fun setFolder(uri: Uri) {
        store.folderUri?.let { old ->
            try { contentResolver.releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        }
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        store.folderUri = uri.toString()
        films = emptyList()
        onResume()
    }

    private fun scan() {
        val folder = store.folderUri ?: return
        if (scanning) return
        scanning = true
        if (films.isEmpty()) refresh.isRefreshing = true
        io.execute {
            val result = try { Library.scan(this, Uri.parse(folder)) } catch (_: Exception) { null }
            runOnUiThread {
                scanning = false
                refresh.isRefreshing = false
                if (result == null) {
                    // Izin folder hilang (folder dihapus/dipindah): minta pilih ulang
                    if (Uri.parse(folder).scheme == "file") autoSetupFailed = true
                    store.folderUri = null
                    onResume()
                    return@runOnUiThread
                }
                films = result
                adapter.rebuild()
            }
        }
    }

    private fun openFilm(f: Film) {
        startActivity(Intent(this, FilmActivity::class.java)
            .putExtra(FilmActivity.EXTRA_URI, f.uri.toString())
            .putExtra(FilmActivity.EXTRA_KEY, f.key))
    }

    private fun play(f: Film, entry: String) {
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_URI, f.uri.toString())
            .putExtra(PlayerActivity.EXTRA_KEY, f.key)
            .putExtra(PlayerActivity.EXTRA_ENTRY, entry))
    }

    // ---------------- Daftar ----------------

    private sealed class Row {
        object Header : Row()
        data class Hero(val film: Film, val entry: String) : Row()
        object Section : Row()
        object Empty : Row()
        data class Item(val film: Film) : Row()
    }

    companion object {
        const val TYPE_HEADER = 0
        const val TYPE_HERO = 1
        const val TYPE_SECTION = 2
        const val TYPE_EMPTY = 3
        const val TYPE_FILM = 4
    }

    inner class LibraryAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows = listOf<Row>()

        fun rebuild() {
            val r = ArrayList<Row>()
            r += Row.Header
            store.lastWatched()?.let { (key, entry) ->
                films.firstOrNull { it.key == key && entry in it.entryNames }?.let { r += Row.Hero(it, entry) }
            }
            r += Row.Section
            if (films.isEmpty()) r += Row.Empty else films.forEach { r += Row.Item(it) }
            rows = r
            notifyDataSetChanged()
        }

        override fun getItemCount() = rows.size

        override fun getItemViewType(position: Int) = when (rows[position]) {
            Row.Header -> TYPE_HEADER
            is Row.Hero -> TYPE_HERO
            Row.Section -> TYPE_SECTION
            Row.Empty -> TYPE_EMPTY
            is Row.Item -> TYPE_FILM
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            val layout = when (viewType) {
                TYPE_HEADER -> R.layout.row_header
                TYPE_HERO -> R.layout.row_hero
                TYPE_SECTION -> R.layout.row_section
                TYPE_EMPTY -> R.layout.row_empty
                else -> R.layout.item_film
            }
            return object : RecyclerView.ViewHolder(inf.inflate(layout, parent, false)) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            val v = h.itemView
            when (val row = rows[position]) {
                Row.Header -> {
                    val folder = store.folderUri?.let { Library.folderName(Uri.parse(it)) } ?: ""
                    v.findViewById<TextView>(R.id.folderName).text = folder
                    v.findViewById<View>(R.id.changeFolder).setOnClickListener { pickFolder.launch(null) }
                    v.findViewById<View>(R.id.settings).setOnClickListener { showSettings(it) }
                }
                is Row.Hero -> bindHero(v, row.film, row.entry)
                Row.Section -> {
                    v.findViewById<TextView>(R.id.count).text = getString(R.string.film_count, films.size)
                }
                Row.Empty -> {
                    val folder = store.folderUri?.let { Library.folderName(Uri.parse(it)) } ?: ""
                    v.findViewById<TextView>(R.id.emptyText).text = getString(R.string.empty_folder, folder)
                }
                is Row.Item -> bindFilm(v, row.film)
            }
        }

        private fun bindHero(v: View, f: Film, entry: String) {
            val idx = f.entryNames.indexOf(entry)
            val p = store.progress(f.key, entry)
            v.findViewById<TextView>(R.id.heroTitle).text = f.title
            val partText = if (f.videos.size > 1) getString(R.string.part_of, idx + 1, f.videos.size) else store.displayName(f.key, entry)
            v.findViewById<TextView>(R.id.heroSub).text = if (p != null && !p.finished && p.durationMs > 0)
                getString(R.string.hero_sub, partText, Fmt.remaining(p.positionMs, p.durationMs).lowercase())
            else partText
            v.findViewById<SegmentBar>(R.id.heroBar).setParts(f.entryNames.map { store.progress(f.key, it)?.fraction ?: 0f })
            Thumbs.loadFilm(v.findViewById(R.id.heroImage), f, entry)
            v.findViewById<TextView>(R.id.heroInitial).text = f.title.take(1).uppercase()
            v.setOnClickListener { play(f, entry) }
            v.findViewById<View>(R.id.heroPlay).setOnClickListener { play(f, entry) }
        }

        private fun bindFilm(v: View, f: Film) {
            val names = f.entryNames
            val prog = names.map { store.progress(f.key, it) }
            v.findViewById<TextView>(R.id.title).text = f.title
            v.findViewById<TextView>(R.id.initial).text = f.title.take(1).uppercase()
            val done = prog.count { it?.finished == true }
            val meta = v.findViewById<TextView>(R.id.meta)
            meta.text = when {
                done == names.size -> getString(R.string.status_done)
                prog.any { it?.started == true } -> {
                    val last = store.lastPartOf(f.key, names)
                    getString(R.string.part_of, names.indexOf(last) + 1, names.size)
                }
                names.size > 1 -> getString(R.string.parts_size, names.size, Fmt.size(f.size))
                else -> Fmt.size(f.size)
            }
            v.findViewById<TextView>(R.id.subInfo).text = SubInfo.forFilm(v.context, Subtitles.states(f.videos, f.subs, f.uri))
            val eps = Episodes.describe(v.context, f.videos.map { it.name })
            val epsView = v.findViewById<TextView>(R.id.epsInfo)
            epsView.text = eps ?: ""
            epsView.visibility = if (eps == null) View.GONE else View.VISIBLE
            v.findViewById<View>(R.id.missingBadge).visibility = if (eps == null) View.GONE else View.VISIBLE
            val bar = v.findViewById<SegmentBar>(R.id.bar)
            bar.visibility = if (prog.any { it?.started == true }) View.VISIBLE else View.GONE
            bar.setParts(prog.map { it?.fraction ?: 0f })
            Thumbs.loadFilm(v.findViewById<ImageView>(R.id.thumb), f, store.lastPartOf(f.key, names))
            v.setOnClickListener { openFilm(f) }
        }
    }
}
