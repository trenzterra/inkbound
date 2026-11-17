package com.onyxnotes.ui

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.onyxnotes.R
import com.onyxnotes.data.NotesDatabase
import com.onyxnotes.data.Page
import com.onyxnotes.pdf.PageComposer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Go to page": a grid of page thumbnails (scrolled to the current page), a slider for moving
 * quickly through long notebooks, and a box to type a page number.
 */
class PagePickerDialog(
    private val activity: AppCompatActivity,
    private val pages: List<Page>,
    private val current: Int,
    private val onPick: (Int) -> Unit,
) : Dialog(activity, R.style.Dialog_OnyxNotes) {

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val thumbs = object : LruCache<Long, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }
    private val jobs = ArrayList<Job>()
    private lateinit var grid: RecyclerView
    private lateinit var label: TextView

    init {
        setTitle("Go to page")
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        // Header: title, page-number box, Go, Close
        val header = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(context).apply {
            text = "Go to page"; textSize = 20f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.BLACK)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val number = EditText(context).apply {
            hint = "1–${pages.size}"
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_GO
            minEms = 4
            gravity = Gravity.CENTER
        }
        header.addView(number)
        val go = button("Go") { number.text.toString().toIntOrNull()?.let { pick(it - 1) } }
        number.setOnEditorActionListener { _, _, _ -> go.performClick(); true }
        header.addView(go)
        header.addView(button("Close") { dismiss() })
        root.addView(header)

        // Slider for long notebooks
        label = TextView(context).apply { textSize = 15f; setTextColor(Color.BLACK); setPadding(0, dp(10), 0, 0) }
        root.addView(label)
        val slider = SeekBar(context).apply {
            max = (pages.size - 1).coerceAtLeast(0)
            progress = current
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { showLabel(p) }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) { scrollTo(sb.progress) }
            })
        }
        root.addView(slider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        showLabel(current)

        // Thumbnail grid
        val columns = ((activity.resources.displayMetrics.widthPixels / density - 32) / 150).toInt().coerceIn(3, 8)
        grid = RecyclerView(context).apply {
            layoutManager = GridLayoutManager(context, columns)
            adapter = ThumbAdapter()
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        scrollTo(current)
        setOnDismissListener { jobs.forEach { it.cancel() } }
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        window?.setWindowAnimations(0)
    }

    private fun showLabel(i: Int) { label.text = "Page ${i + 1} of ${pages.size}  —  slide, then tap a page" }

    private fun scrollTo(i: Int) {
        (grid.layoutManager as GridLayoutManager).scrollToPositionWithOffset(i.coerceIn(0, (pages.size - 1).coerceAtLeast(0)), dp(8))
    }

    private fun pick(i: Int) {
        if (i !in pages.indices) { label.text = "There is no page ${i + 1} (1–${pages.size})"; return }
        dismiss(); onPick(i)
    }

    private fun button(text: String, onClick: () -> Unit) = TextView(context).apply {
        this.text = text
        textSize = 16f
        setTextColor(context.getColorStateList(R.color.tool_text))
        setBackgroundResource(R.drawable.tool_bg)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(10), dp(14), dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) }
        setOnClickListener { onClick() }
    }

    private class Holder(val frame: FrameLayout, val image: ImageView, val number: TextView) : RecyclerView.ViewHolder(frame)

    private inner class ThumbAdapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = pages.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val frame = FrameLayout(context).apply {
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins(dp(5), dp(5), dp(5), dp(5)) }
            }
            val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true }
            frame.addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(170)))
            val number = TextView(context).apply {
                textSize = 13f; setTextColor(Color.BLACK); setBackgroundColor(Color.WHITE)
                setPadding(dp(6), dp(1), dp(6), dp(1))
            }
            frame.addView(number, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            return Holder(frame, image, number)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val page = pages[position]
            h.number.text = "${position + 1}"
            val isCurrent = position == this@PagePickerDialog.current
            h.frame.background = GradientDrawable().apply {
                setColor(Color.WHITE)
                setStroke(if (isCurrent) dp(4) else dp(1), if (isCurrent) Color.BLACK else Color.GRAY)
                cornerRadius = dp(4).toFloat()
            }
            h.number.setTypeface(null, if (isCurrent) Typeface.BOLD else Typeface.NORMAL)
            h.frame.setOnClickListener { pick(position) }
            h.image.tag = page.id
            val cached = thumbs.get(page.id)
            if (cached != null) { h.image.setImageBitmap(cached); return }
            h.image.setImageDrawable(null)
            jobs += activity.lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) { render(page) }
                if (bmp != null) thumbs.put(page.id, bmp)
                if (h.image.tag == page.id) h.image.setImageBitmap(bmp)
            }
        }
    }

    private fun render(page: Page): Bitmap? = runCatching {
        val w = dp(130)
        val h = (w * page.height / page.width).toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val s = w / page.width
        c.scale(s, s)
        PageComposer.draw(context, c, page, NotesDatabase.get(context).loadStrokes(page.id), s)
        bmp
    }.getOrNull()
}
