package com.baksotumpah.ziptonton

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import android.os.Bundle
import android.annotation.SuppressLint
import android.text.InputFilter
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.Executors

/** Halaman satu film (satu ZIP): cuplikan, tombol lanjut, dan daftar part. */
class FilmActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_KEY = "key"
    }

    private lateinit var store: Store
    private lateinit var key: String
    private lateinit var uri: Uri
    private var film: Film? = null
    private val parts = mutableListOf<ZipItem>()
    private var allSubs: List<SubFile> = emptyList()   // untuk keterangan CC
    private val adapter = PartAdapter()
    private lateinit var touchHelper: ItemTouchHelper
    private lateinit var editBtn: TextView
    private var editMode = false   // tombol urutan & pensil hanya ada saat mode edit
    private val io = Executors.newSingleThreadExecutor()

    private val pickSub = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onSubPicked(uri)
    }

    // ---- Tambah subtitle: salin file .srt/.vtt/.ass ke folder film dengan nama yang cocok ----

    private fun startAddSubtitle() {
        val f = film
        if (f == null || f.uri.scheme != "file") { Toast.makeText(this, R.string.add_sub_need_zt, Toast.LENGTH_LONG).show(); return }
        pickSub.launch(arrayOf("*/*"))
    }

    private fun displayNameOf(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun onSubPicked(uri: Uri) {
        val picked = displayNameOf(uri) ?: uri.lastPathSegment ?: ""
        if (!Subtitles.isSubName(picked)) { Toast.makeText(this, R.string.add_sub_bad, Toast.LENGTH_LONG).show(); return }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.add_sub_scope)
            .setItems(arrayOf(getString(R.string.add_sub_all), getString(R.string.add_sub_one))) { _, which ->
                if (which == 0) copySubtitle(uri, picked, null)
                else {
                    val names = parts.map { store.displayName(key, it.name) }.toTypedArray()
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.add_sub_pick_part)
                        .setItems(names) { _, i -> copySubtitle(uri, picked, parts[i].name) }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** [part] null = berlaku untuk semua part (nama mengikuti ZIP); selain itu nama mengikuti part tersebut. */
    private fun copySubtitle(src: Uri, picked: String, part: String?) {
        val zip = java.io.File(film?.uri?.path ?: return)
        val dir = zip.parentFile ?: return
        val base = if (part == null) zip.nameWithoutExtension else part.substringAfterLast('/').substringBeforeLast('.')
        val lang = Subtitles.langOf(picked)?.second
        val ext = picked.substringAfterLast('.').lowercase()
        io.execute {
            val ok = try {
                var target = java.io.File(dir, base + (if (lang != null) ".$lang" else "") + ".$ext")
                var n = 2
                while (target.exists()) { target = java.io.File(dir, base + (if (lang != null) ".$lang" else "") + " ($n).$ext"); n++ }
                val input = contentResolver.openInputStream(src) ?: throw java.io.IOException("tidak bisa dibuka")
                input.use { ins ->
                    target.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val r = ins.read(buf)
                            if (r < 0) break
                            total += r
                            if (total > Subtitles.MAX_SIZE) throw java.io.IOException("file terlalu besar")
                            out.write(buf, 0, r)
                        }
                    }
                }
                target.name
            } catch (_: Exception) { null }
            if (ok != null) {
                // pindai ulang supaya subtitle baru dikenali (daftar di memori diperbarui)
                try { store.folderUri?.let { Library.scan(this, Uri.parse(it)) } } catch (_: Exception) {}
                val ixSubs = try { Library.loadIndexed(this, film?.uri ?: Uri.EMPTY).subs } catch (_: Exception) { emptyList() }
                allSubs = Library.subsFor(key) ?: ixSubs
            }
            runOnUiThread {
                if (ok != null) { Toast.makeText(this, getString(R.string.add_sub_done, ok), Toast.LENGTH_LONG).show(); adapter.rebuild() }
                else Toast.makeText(this, R.string.add_sub_fail, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_film)
        store = Store(this)
        uri = Uri.parse(intent.getStringExtra(EXTRA_URI) ?: run { finish(); return })
        key = intent.getStringExtra(EXTRA_KEY) ?: run { finish(); return }

        findViewById<View>(R.id.back).setOnClickListener { finish() }
        editBtn = findViewById(R.id.editBtn)
        editBtn.setOnClickListener { setEditMode(!editMode) }
        findViewById<View>(R.id.more).setOnClickListener { v ->
            PopupMenu(this, v).apply {
                menu.add(0, 1, 0, R.string.reset_progress)
                menu.add(0, 2, 1, R.string.reset_order)
                menu.add(0, 3, 2, if (store.hideWatched(key)) R.string.show_watched else R.string.hide_watched)
                menu.add(0, 4, 3, R.string.add_sub)
                setOnMenuItemClickListener { item ->
                    if (item.itemId == 4) {
                        startAddSubtitle()
                    } else if (item.itemId == 3) {
                        store.setHideWatched(key, !store.hideWatched(key))
                        adapter.rebuild()
                    } else if (item.itemId == 2) {
                        store.clearOrder(key)
                        film?.let { parts.clear(); parts.addAll(it.videos.sortedWith(ZipIndex.naturalOrder)) }
                        adapter.rebuild()
                    } else {
                        MaterialAlertDialogBuilder(this@FilmActivity)
                            .setTitle(R.string.reset_title)
                            .setMessage(R.string.reset_msg)
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.reset) { _, _ -> store.resetFilm(key); adapter.rebuild() }
                            .show()
                    }
                    true
                }
                show()
            }
        }
        val list = findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(this@FilmActivity)
            adapter = this@FilmActivity.adapter
        }
        touchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun isLongPressDragEnabled() = false
            override fun isItemViewSwipeEnabled() = false
            override fun getMovementFlags(rv: RecyclerView, vh: RecyclerView.ViewHolder) =
                if (vh.bindingAdapterPosition <= 0 || !editMode) 0 else makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val from = vh.bindingAdapterPosition; val to = target.bindingAdapterPosition
                if (from <= 0 || to <= 0) return false
                parts.add(to - 1, parts.removeAt(from - 1))
                adapter.notifyItemMoved(from, to)
                return true
            }
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {}
            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                store.saveOrder(key, parts.map { it.name })
                rv.post { adapter.rebuild() }   // perbarui nomor & bar progres
            }
        })
        touchHelper.attachToRecyclerView(list)

        io.execute {
            val f = try {
                val ix = Library.loadIndexed(this, uri)
                allSubs = Library.ensureSubs(this, key, store.folderUri) ?: ix.subs
                val videos = ix.videos
                val name = key.substringAfterLast('/')
                Film(key, uri, name.substringBeforeLast('.'), 0L, 0L, videos)
            } catch (_: Exception) { null }
            runOnUiThread {
                if (f == null || f.videos.isEmpty()) { finish(); return@runOnUiThread }
                film = f
                parts.clear(); parts.addAll(store.applyOrder(key, f.videos))
                adapter.rebuild()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        adapter.rebuild()
    }

    private fun setEditMode(on: Boolean) {
        editMode = on
        editBtn.setText(if (on) R.string.edit_done else R.string.edit)
        adapter.rebuild()
    }

    /** Ubah nama tampilan part. File di dalam ZIP tidak diubah; nama hanya tersimpan di aplikasi. */
    private fun renamePart(item: ZipItem) {
        val input = EditText(this).apply {
            setText(store.displayName(key, item.name))
            setSelection(text.length)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(InputFilter.LengthFilter(120))
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        val b = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rename_title)
            .setView(box)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.rename_save) { _, _ ->
                store.setAlias(key, item.name, input.text.toString())
                adapter.rebuild()
            }
        if (store.hasAlias(key, item.name)) {
            b.setNeutralButton(R.string.rename_restore) { _, _ ->
                store.setAlias(key, item.name, null)
                adapter.rebuild()
            }
        }
        b.show()
    }

    private fun play(entry: String) {
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra(PlayerActivity.EXTRA_URI, uri.toString())
            .putExtra(PlayerActivity.EXTRA_KEY, key)
            .putExtra(PlayerActivity.EXTRA_ENTRY, entry))
    }

    inner class PartAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        // Tanpa filter, items adalah list yang sama dengan parts (supaya tarik-geser langsung berlaku).
        private var items: List<ZipItem> = parts

        fun rebuild() {
            items = if (store.hideWatched(key) && !editMode) parts.filter { store.progress(key, it.name)?.finished != true } else parts
            notifyDataSetChanged()
        }

        override fun getItemCount() = if (film != null) items.size + 1 else 0
        override fun getItemViewType(position: Int) = if (position == 0) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val layout = if (viewType == 0) R.layout.row_film_header else R.layout.item_part
            return object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(layout, parent, false)) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            val f = film ?: return
            val v = h.itemView
            if (position == 0) bindHeader(v, f) else bindPart(h, v, f, items[position - 1], parts.indexOf(items[position - 1]) + 1)
        }

        private fun bindHeader(v: View, f: Film) {
            val names = parts.map { it.name }
            val totalSize = parts.sumOf { it.size }
            v.findViewById<TextView>(R.id.title).text = f.title
            v.findViewById<TextView>(R.id.initial).text = f.title.take(1).uppercase()
            v.findViewById<TextView>(R.id.meta).text =
                if (names.size > 1) getString(R.string.parts_size, names.size, Fmt.size(totalSize)) else Fmt.size(totalSize)
            v.findViewById<TextView>(R.id.subInfo).text = SubInfo.forFilm(v.context, Subtitles.states(parts, allSubs, f.uri))
            val eps = Episodes.describe(v.context, parts.map { it.name })
            val epsView = v.findViewById<TextView>(R.id.epsInfo)
            epsView.text = eps ?: ""
            epsView.visibility = if (eps == null) View.GONE else View.VISIBLE
            v.findViewById<SegmentBar>(R.id.bar).setParts(names.map { store.progress(f.key, it)?.fraction ?: 0f })
            val target = store.lastPartOf(f.key, names) ?: names.first()
            val idx = names.indexOf(target)
            val p = store.progress(f.key, target)
            val btn = v.findViewById<MaterialButton>(R.id.primary)
            btn.text = when {
                p != null && !p.finished && p.positionMs > 0 ->
                    if (names.size > 1) getString(R.string.continue_part_at, idx + 1, Fmt.time(p.positionMs))
                    else getString(R.string.continue_at, Fmt.time(p.positionMs))
                names.size > 1 -> getString(R.string.play_part, idx + 1)
                else -> getString(R.string.play)
            }
            btn.setOnClickListener { play(target) }
            Thumbs.loadFilm(v.findViewById<ImageView>(R.id.backdrop), f, target)
        }

        @SuppressLint("ClickableViewAccessibility")
        private fun bindPart(h: RecyclerView.ViewHolder, v: View, f: Film, item: ZipItem, number: Int) {
            val p = store.progress(f.key, item.name)
            v.findViewById<TextView>(R.id.title).text = store.displayName(f.key, item.name)
            v.findViewById<TextView>(R.id.number).text = number.toString()
            v.findViewById<TextView>(R.id.meta).text = when {
                p == null || !p.started -> getString(R.string.not_watched, Fmt.size(item.size))
                p.finished -> getString(R.string.status_done)
                else -> Fmt.remaining(p.positionMs, p.durationMs)
            }
            v.findViewById<TextView>(R.id.subInfo).text = SubInfo.forPart(v.context, Subtitles.stateOf(item, allSubs, parts.size, f.uri))
            val dur = v.findViewById<TextView>(R.id.duration)
            dur.visibility = if (p != null && p.durationMs > 0) View.VISIBLE else View.GONE
            dur.text = p?.let { Fmt.time(it.durationMs) }
            val bar = v.findViewById<SegmentBar>(R.id.bar)
            bar.visibility = if (p?.started == true) View.VISIBLE else View.GONE
            bar.setParts(listOf(p?.fraction ?: 0f))
            Thumbs.loadPart(v.findViewById(R.id.thumb), f, item)
            v.setOnClickListener { play(item.name) }
            v.setOnLongClickListener {
                val finished = p?.finished == true
                PopupMenu(this@FilmActivity, v).apply {
                    menu.add(0, 1, 0, if (finished) R.string.mark_unwatched else R.string.mark_watched)
                    setOnMenuItemClickListener {
                        if (finished) store.markUnwatched(f.key, item.name)
                        else store.markFinished(f.key, item.name, p?.durationMs ?: 0L)
                        rebuild()
                        true
                    }
                    show()
                }
                true
            }
            v.findViewById<View>(R.id.handle).visibility = if (editMode) View.VISIBLE else View.GONE
            val pencil = v.findViewById<View>(R.id.rename)
            pencil.visibility = if (editMode) View.VISIBLE else View.GONE
            pencil.setOnClickListener { renamePart(item) }
            v.findViewById<View>(R.id.handle).setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) touchHelper.startDrag(h)
                true
            }
        }
    }
}
