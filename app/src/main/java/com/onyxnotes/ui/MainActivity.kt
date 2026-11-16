package com.onyxnotes.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.onyxnotes.data.DbWriter
import com.onyxnotes.data.Notebook
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.PageGeometry
import com.onyxnotes.data.PageTemplate
import com.onyxnotes.databinding.ActivityMainBinding
import com.onyxnotes.databinding.ItemNotebookBinding
import com.onyxnotes.export.PdfExporter
import com.onyxnotes.ink.PageRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var db: NotesDatabase
    private val adapter = NotebookAdapter()
    private var pendingExport: Notebook? = null

    private val exportPdf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val nb = pendingExport ?: return@registerForActivityResult
        uri ?: return@registerForActivityResult
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { contentResolver.openOutputStream(uri)!!.use { PdfExporter.writeNotebook(this@MainActivity, nb, it) } }
            }
            toast(if (r.isSuccess) "Exported “${nb.title}”" else "Export failed: ${r.exceptionOrNull()?.message}")
        }
    }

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

        b.newNotebook.setOnClickListener { newNotebookDialog() }
        b.backup.setOnClickListener { startActivity(android.content.Intent(this, BackupActivity::class.java)) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        lifecycleScope.launch {
            val list = DbWriter.read { db.listNotebooks() }
            adapter.submit(list)
            b.empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun newNotebookDialog() {
        val input = EditText(this).apply {
            hint = "Notebook name"
            setText("Notebook ${DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date())}")
            selectAll()
        }
        val templates = PageTemplate.entries.map { it.label }.toTypedArray()
        var chosen = PageTemplate.LINED.ordinal
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this).setTitle("New notebook").setView(container)
            .setSingleChoiceItems(templates, chosen) { _, w -> chosen = w }
            .setPositiveButton("Create") { _, _ ->
                val title = input.text.toString().trim().ifEmpty { "Untitled" }
                lifecycleScope.launch {
                    val id = DbWriter.read { db.createNotebook(title, PageTemplate.entries[chosen]) }
                    startActivity(NotebookActivity.intent(this@MainActivity, id))
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun notebookMenu(anchor: View, nb: Notebook) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "Open")
            menu.add(0, 2, 0, "Rename…")
            menu.add(0, 3, 0, "Export as PDF…")
            menu.add(0, 4, 0, "Delete…")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> startActivity(NotebookActivity.intent(this@MainActivity, nb.id))
                    2 -> renameDialog(nb)
                    3 -> { pendingExport = nb; exportPdf.launch(PdfExporter.fileNameFor(nb)) }
                    4 -> deleteDialog(nb)
                }
                true
            }
            show()
        }
    }

    private fun renameDialog(nb: Notebook) {
        val input = EditText(this).apply { setText(nb.title); selectAll() }
        AlertDialog.Builder(this).setTitle("Rename").setView(input)
            .setPositiveButton("Save") { _, _ ->
                lifecycleScope.launch {
                    DbWriter.read { db.renameNotebook(nb.id, input.text.toString().trim().ifEmpty { nb.title }) }
                    refresh()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun deleteDialog(nb: Notebook) {
        AlertDialog.Builder(this).setTitle("Delete “${nb.title}”?")
            .setMessage("All ${nb.pageCount} page(s) will be deleted. Earlier backups are not affected.")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch { DbWriter.read { db.deleteNotebook(nb.id) }; refresh() }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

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
            h.v.subtitle.text = "${nb.pageCount} page${if (nb.pageCount == 1) "" else "s"} · ${dateFmt.format(Date(nb.updatedAt))}"
            h.v.root.setOnClickListener { startActivity(NotebookActivity.intent(this@MainActivity, nb.id)) }
            h.v.root.setOnLongClickListener { notebookMenu(it, nb); true }
            h.v.menu.setOnClickListener { notebookMenu(it, nb) }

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
        c.scale(w / PageGeometry.WIDTH, w / PageGeometry.WIDTH)
        PageRenderer.drawPage(c, page.template, db.loadStrokes(page.id))
        return bmp
    }
}
