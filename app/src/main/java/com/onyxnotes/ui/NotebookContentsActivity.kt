package com.onyxnotes.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.onyxnotes.data.DbWriter
import com.onyxnotes.data.Notebook
import com.onyxnotes.data.NotebookSort
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.databinding.ActivityContentsBinding
import com.onyxnotes.databinding.ItemSubnotebookBinding
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * A notebook's sub-notebooks, as a list. Each sub-notebook has its own pages and can hold
 * sub-notebooks of its own, so topics can be organised as deeply as you like.
 */
class NotebookContentsActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_ID = "notebook_id"
        private const val SORT_KEY = "sort_children"
        fun intent(c: Context, notebookId: Long) =
            Intent(c, NotebookContentsActivity::class.java).putExtra(EXTRA_ID, notebookId)
    }

    private lateinit var b: ActivityContentsBinding
    private lateinit var db: NotesDatabase
    private var notebookId = -1L
    private var notebook: Notebook? = null
    private val adapter = Adapter()
    private val actions = NotebookActions(this) { refresh() }
    private val dateFmt = DateFormat.getDateInstance(DateFormat.MEDIUM)
    private var sort = NotebookSort.MANUAL

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityContentsBinding.inflate(layoutInflater)
        setContentView(b.root)
        db = NotesDatabase.get(this)
        notebookId = intent.getLongExtra(EXTRA_ID, -1)

        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = adapter
        b.list.itemAnimator = null

        b.back.setOnClickListener { finish() }
        b.openPages.setOnClickListener {
            startActivity(NotebookActivity.intent(this, notebookId, fromContents = true))
        }
        b.newSub.setOnClickListener { notebook?.let { actions.newNotebookDialog(parent = it, openAfter = false) } }
        b.menu.setOnClickListener { v -> notebook?.let { actions.menu(v, it) } }
        b.importPdf.setOnClickListener { notebook?.let { actions.importPdf(parent = it) } }
        b.sort.setOnClickListener { actions.sortDialog(SORT_KEY, NotebookSort.entries.toList()) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        lifecycleScope.launch {
            val path = DbWriter.read { db.ancestry(notebookId) }
            val nb = path.lastOrNull()
            if (nb == null) { finish(); return@launch } // deleted
            notebook = nb
            sort = NotebookActions.sortFor(this@NotebookContentsActivity, SORT_KEY, NotebookSort.MANUAL)
            b.sort.text = sort.label
            val children = DbWriter.read { db.listChildren(notebookId, sort) }
            b.breadcrumb.text = if (path.size > 1) path.dropLast(1).joinToString(" › ") { it.title } + " ›" else "Library ›"
            b.title.text = nb.title
            b.openPages.text = "Open “${nb.title}” pages (${nb.pageCount})"
            b.count.text = when (children.size) {
                0 -> "No sub-notebooks yet"
                1 -> "1 sub-notebook"
                else -> "${children.size} sub-notebooks"
            }
            b.empty.visibility = if (children.isEmpty()) View.VISIBLE else View.GONE
            adapter.submit(children)
        }
    }

    private inner class Holder(val v: ItemSubnotebookBinding) : RecyclerView.ViewHolder(v.root)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        private var items: List<Notebook> = emptyList()
        fun submit(list: List<Notebook>) { items = list; notifyDataSetChanged() }
        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemSubnotebookBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(h: Holder, position: Int) {
            val nb = items[position]
            h.v.number.text = "${position + 1}."
            h.v.title.text = nb.title
            h.v.subtitle.text = NotebookActions.subtitle(nb, dateFmt.format(Date(nb.datedAt)))
            h.v.chevron.text = if (nb.childCount > 0) "☰ ›" else "›"
            h.v.root.setOnClickListener { actions.open(nb) }
            val menu = { v: View ->
                actions.menu(v, nb, canReorder = sort == NotebookSort.MANUAL, isFirst = position == 0, isLast = position == items.lastIndex)
            }
            h.v.root.setOnLongClickListener { menu(it); true }
            h.v.menu.setOnClickListener { menu(it) }
        }
    }
}
