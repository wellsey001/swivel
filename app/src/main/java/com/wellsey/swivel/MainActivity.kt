package com.wellsey.swivel

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Outline
import android.net.Uri
import android.os.Bundle
import android.util.LruCache
import android.view.Gravity
import android.view.View as Box
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Every recording found, newest first. */
class MainActivity : Activity() {
    private lateinit var library: Library
    private lateinit var body: FrameLayout
    private var found = emptyList<Recording<Uri>>()
    private val pictures = LruCache<String, Bitmap>(60)
    private val maker = Executors.newFixedThreadPool(2)
    private var looking = 0

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        library = Library(this)
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(12), dp(12), dp(12))
            addView(words(getString(R.string.app_name), 26f, bold = true).apply { isAccessibilityHeading = true }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(button("Add videos") { add() })
        }
        body = FrameLayout(this)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Look.ink)
            addView(top); addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
            setOnApplyWindowInsetsListener { v, i -> val s = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()); v.setPadding(s.left, s.top, s.right, s.bottom); i }
        })
    }

    override fun onResume() { super.onResume(); refresh() }
    override fun onDestroy() { super.onDestroy(); maker.shutdownNow() }

    private fun refresh() {
        val me = ++looking
        thread { val r = library.recordings(); runOnUiThread { if (me == looking && !isDestroyed) { found = r; fill() } } }
    }

    private fun fill() {
        body.removeAllViews()
        if (found.isEmpty()) { body.addView(empty()); return }
        body.addView(GridView(this).apply {
            numColumns = if (resources.configuration.screenWidthDp > 600) 4 else 2
            horizontalSpacing = dp(10); verticalSpacing = dp(14); setPadding(dp(16), dp(4), dp(16), dp(24)); clipToPadding = false
            selector = android.graphics.drawable.ColorDrawable(0)
            adapter = Cards()
            setOnItemClickListener { _, _, i, _ -> open(found[i]) }
        })
    }

    private fun empty(): Box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(32), 0, dp(32), dp(48))
        val away = library.folders.isNotEmpty()
        addView(words(if (away) "No 360 videos here" else "Add your 360 videos", 22f, bold = true).apply { gravity = Gravity.CENTER })
        addView(words(if (away) "If they're on your camera or its card, plug it in and come back. Otherwise add another folder."
            else "Plug in your camera or its memory card and choose its DCIM folder. You can edit straight from there, without copying anything first.", 15f, Look.quiet)
            .apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(22)); setLineSpacing(0f, 1.15f) })
        addView(button("Choose a folder", true) { pickFolder() })
        addView(button("Pick files instead") { pickFiles() }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
    }

    private fun add() {
        val choices = mutableListOf("Choose a folder", "Pick files")
        if (library.folders.isNotEmpty()) choices += "Start the list again"
        AlertDialog.Builder(this).setItems(choices.toTypedArray()) { _, i ->
            when (i) { 0 -> pickFolder(); 1 -> pickFiles(); else -> { library.forgetAll(); refresh() } }
        }.show()
    }

    private fun pickFolder() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), FOLDER)
    private fun pickFiles() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), FILES)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (result != RESULT_OK || data == null) return
        if (request == FOLDER) data.data?.let { library.addFolder(it) }
        if (request == FILES) {
            val many = data.clipData
            val all = if (many != null) (0 until many.itemCount).map { many.getItemAt(it).uri } else listOfNotNull(data.data)
            library.addFiles(all)
            thread {
                if (library.recordings().isEmpty()) runOnUiThread {
                    if (!isDestroyed) AlertDialog.Builder(this).setMessage("Those aren't 360 originals. They have names like VID_20260816_141502_00_007.insv. If there's a second one with _10_ in its name, pick both together.")
                        .setPositiveButton("OK", null).show()
                }
            }
        }
    }

    private fun open(r: Recording<Uri>) = startActivity(Intent(this, EditorActivity::class.java).putExtra("id", r.id)
        .putExtra("main", r.main).putExtra("second", r.second).putExtra("small", r.small))

    private inner class Cards : BaseAdapter() {
        override fun getCount() = found.size
        override fun getItem(i: Int) = found[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: Box?, parent: ViewGroup): Box {
            val r = found[i]
            val card = old as? LinearLayout ?: LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(object : ImageView(context) {
                    override fun onMeasure(w: Int, h: Int) { val s = MeasureSpec.getSize(w); setMeasuredDimension(s, s * 9 / 16) }
                }.apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Look.panel); clipToOutline = true
                    outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: Box, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(12).toFloat()) }
                }, LinearLayout.LayoutParams(-1, -2))
                addView(words("", 14f).apply { setPadding(dp(2), dp(7), 0, 0) })
                addView(words("", 12.5f, Look.quiet).apply { setPadding(dp(2), dp(1), 0, 0) })
            }
            val image = card.getChildAt(0) as ImageView
            (card.getChildAt(1) as android.widget.TextView).text = Names.title(r.id)
            (card.getChildAt(2) as android.widget.TextView).text = if (library.edited(r.id)) "Edited" else if (r.small == null) "No preview copy, so slower to edit" else "Clip ${r.id.substringAfterLast('_').trimStart('0')}"
            image.tag = r.id; image.setImageBitmap(pictures.get(r.id))
            if (pictures.get(r.id) == null) maker.execute {
                val p = library.thumb(r) ?: return@execute
                runOnUiThread { pictures.put(r.id, p); if (image.tag == r.id) image.setImageBitmap(p) }
            }
            return card
        }
    }

    private companion object { const val FOLDER = 1; const val FILES = 2 }
}
