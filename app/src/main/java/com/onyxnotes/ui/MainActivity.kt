package com.onyxnotes.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.onyxnotes.data.DbWriter
import com.onyxnotes.data.Notebook
import com.onyxnotes.data.NotebookSort
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageGeometry
import com.onyxnotes.databinding.ActivityMainBinding
import com.onyxnotes.databinding.ItemNotebookBinding
import com.onyxnotes.pdf.PageComposer
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class MainActivity : AppCompatActivity() {

    companion object {
        private const val SORT_KEY = "sort_library"
        private val LIBRARY_SORTS = listOf(NotebookSort.RECENT, NotebookSort.DATE_NEW, NotebookSort.DATE_OLD, NotebookSort.NAME)
    }

    private lateinit var b: ActivityMainBinding
    private lateinit var db: NotesDatabase
    private val adapter = NotebookAdapter()
    private val actions = NotebookActions(this) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        db = NotesDatabase.get(this)

        val spanDp = 200
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        b.list.layoutManager = GridLayoutManager(this, (widthDp / spanDp).toInt().coerceAtLeast(2))
        b.list.adapter = adapter
        b.list.itemAnimator = null // no animations on e-ink

        b.newNotebook.setOnClickListener { actions.newNotebookDialog() }
        b.importPdf.setOnClickListener { actions.importPdf() }
        b.sort.setOnClickListener { actions.sortDialog(SORT_KEY, LIBRARY_SORTS) }
        b.backup.setOnClickListener { startActivity(android.content.Intent(this, BackupActivity::class.java)) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        lifecycleScope.launch {
            val sort = NotebookActions.sortFor(this@MainActivity, SORT_KEY, NotebookSort.RECENT)
            val list = DbWriter.read { db.listNotebooks(sort) }
            b.sort.text = sort.label
            adapter.submit(list)
            b.empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    // ------------------------------------------------------------------ grid

    private val thumbs = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private inner class Holder(val v: ItemNotebookBinding) : RecyclerView.ViewHolder(v.root)

    private inner class NotebookAdapter : RecyclerView.Adapter<Holder>() {
        private var items: List<Notebook> = emptyList()
        private val dateFmt = DateFormat.getDateInstance(DateFormat.MEDIUM)

        fun submit(list: List<Notebook>) { items = list; notifyDataSetChanged() }
        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemNotebookBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(h: Holder, position: Int) {
            val nb = items[position]
            h.v.title.text = nb.title
            h.v.subtitle.text = NotebookActions.subtitle(nb, dateFmt.format(Date(nb.datedAt)))
            h.v.root.setOnClickListener { actions.open(nb) }
            h.v.root.setOnLongClickListener { actions.menu(it, nb); true }
            h.v.menu.setOnClickListener { actions.menu(it, nb) }

            val key = "${nb.id}:${nb.updatedAt}"
            h.v.thumb.tag = key
            val cached = thumbs.get(key)
            if (cached != null) { h.v.thumb.setImageBitmap(cached); return }
            h.v.thumb.setImageDrawable(null)
            lifecycleScope.launch {
                val bmp = DbWriter.read { renderThumb(nb) } ?: return@launch
                thumbs.put(key, bmp)
                if (h.v.thumb.tag == key) h.v.thumb.setImageBitmap(bmp)
            }
        }
    }

    private fun renderThumb(nb: Notebook): Bitmap? {
        val page = db.listPages(nb.id).firstOrNull() ?: return null
        val w = 300
        val h = (w * PageGeometry.HEIGHT / PageGeometry.WIDTH).toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val scale = w / PageGeometry.WIDTH
        c.scale(scale, scale)
        PageComposer.draw(this, c, page, db.loadStrokes(page.id), scale)
        return bmp
    }
}
