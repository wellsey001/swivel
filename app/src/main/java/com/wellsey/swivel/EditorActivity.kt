package com.wellsey.swivel

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View as Box
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln

/** Editing one recording: drag the picture to point the camera, and that's most of it. */
class EditorActivity : Activity(), Preview.Listener {
    private lateinit var library: Library
    private lateinit var name: String
    private var clip: Clip? = null
    private var preview: Preview? = null
    private var edit = Edit(0, 1)
    private var at = 0L
    private var playing = false
    private val past = ArrayDeque<Edit>()

    // Recording a camera move while the video plays
    private var path: ArrayList<Key>? = null
    private var live = View()

    private lateinit var root: FrameLayout
    private lateinit var stage: Stage
    private lateinit var screen: SurfaceView
    private lateinit var timeline: Timeline
    private lateinit var time: TextView
    private lateinit var hint: TextView
    private lateinit var play: TextView
    private lateinit var key: TextView
    private lateinit var record: TextView
    private lateinit var undo: TextView
    private lateinit var export: TextView
    private lateinit var options: LinearLayout
    private var panel = "Lens"
    private val tabs = LinkedHashMap<String, TextView>()
    private var cover: Box? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        library = Library(this)
        name = intent.getStringExtra("id") ?: return finish()
        build()
        @Suppress("DEPRECATION")
        val r = Recording<Uri>(name, intent.getParcelableExtra("main") ?: return finish(), intent.getParcelableExtra("second"), intent.getParcelableExtra("small"))
        cover("Opening", null)
        thread {
            val made = runCatching { Clip.open(this, r) }
            runOnUiThread { if (!isDestroyed) made.fold({ ready(it) }, { e ->
                sorry(when (e) { is Trouble, is NotInsta360 -> e.message!!; is java.io.FileNotFoundException, is SecurityException -> "That file has gone. If it's on the camera or a card, plug it back in."
                    else -> "This recording can't be opened: ${e.message}" })
            }) }
        }
    }

    private fun ready(c: Clip) {
        clip = c
        edit = library.load(name, c.duration)
        at = edit.start
        timeline.length = c.duration
        val p = Preview(applicationContext, c, this); preview = p
        if (screen.holder.surface.isValid) p.screen(screen.holder.surface, screen.width, screen.height)
        uncover(); refresh(); p.seek(at)
        if (!c.calibrated) hint("No lens calibration in this file, so the join may show.")
        else if (!c.motion.works) hint("No motion data in this file, so it can't be steadied.")
        else hint("Drag the picture to look around. Pinch to zoom.")
        if (Export.state is Export.State.Going) export(false)
    }

    private fun sorry(why: String) {
        AlertDialog.Builder(this).setMessage(why).setPositiveButton("OK") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
    }

    // ---------- the screen ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun build() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        undo = button("Undo") { past.removeLastOrNull()?.let { edit = it; changed() } }
        export = button("Export", true) { chooseExport() }
        time = words("0:00.0", 14f, Look.quiet).apply { gravity = Gravity.CENTER; fontFeatureSettings = "tnum" }
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(button("Back") { finish() }); addView(time, LinearLayout.LayoutParams(0, -2, 1f))
            addView(row(context, undo, export))
        }
        screen = SurfaceView(this)
        screen.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) { preview?.screen(h.surface, w, ht) }
            override fun surfaceDestroyed(h: SurfaceHolder) { halt(); preview?.screen(null, 0, 0) }
        })
        hint = words("", 13.5f, Look.text).apply { background = pill(0xCC101216.toInt(), 14); setPadding(dp(14), dp(8), dp(14), dp(8)); visibility = Box.GONE }
        stage = Stage()
        stage.contentDescription = "The picture. Drag to look around, pinch to zoom, twist to lean."
        play = button("Play") { if (playing) halt() else start() }
        key = button("Add point") { togglePoint() }
        record = button("Record a move") { if (path != null) halt() else startMove() }
        val transport = LinearLayout(this).apply {
            gravity = Gravity.CENTER; setPadding(dp(12), dp(10), dp(12), dp(2))
            for ((i, v) in listOf(play, key, record).withIndex()) addView((v as TextView).apply { setPadding(dp(6), 0, dp(6), 0); maxLines = 1 }, LinearLayout.LayoutParams(0, -2, if (i == 0) 0.8f else 1.25f).apply { if (i > 0) marginStart = dp(8) })
        }
        timeline = Timeline(this)
        timeline.onScrub = { t -> if (path == null) { if (playing) halt(); at = t; preview?.seek(t); position() } }
        timeline.onKey = { k -> if (path == null) { halt(); go(k.at) } }
        options = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(dp(12), 0, dp(12), 0) }
        val tabRow = LinearLayout(this).apply { setPadding(dp(8), dp(4), dp(8), dp(6)) }
        for (n in listOf("Lens", "Shape", "Steady", "Trim", "Join")) {
            val t = words(n, 14f, bold = true).apply {
                gravity = Gravity.CENTER; minHeight = dp(46); isClickable = true; isFocusable = true
                background = pill(0); setOnClickListener { panel = n; refresh() }
            }
            tabs[n] = t; tabRow.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(top); addView(stage, LinearLayout.LayoutParams(-1, 0, 1f)); addView(transport)
            addView(timeline, LinearLayout.LayoutParams(-1, dp(76)))
            addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; addView(options, FrameLayout.LayoutParams(-2, -1)) }, LinearLayout.LayoutParams(-1, dp(56)))
            addView(tabRow)
        }
        root = FrameLayout(this).apply {
            setBackgroundColor(Look.ink); addView(column)
            setOnApplyWindowInsetsListener { v, i -> val s = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()); v.setPadding(s.left, s.top, s.right, s.bottom); i }
        }
        setContentView(root)
    }

    /** Holds the picture at the chosen shape, and turns fingers into camera moves. */
    private inner class Stage : FrameLayout(this@EditorActivity) {
        private var x = 0f; private var y = 0f; private var span = 0f; private var angle = 0f; private var fingers = 0
        private var leaning = false; private var turned = 0f
        private var from: View? = null

        init {
            addView(screen, LayoutParams(-1, -1, Gravity.CENTER))
            addView(hint, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(12) })
        }

        override fun onMeasure(w: Int, h: Int) {
            val a = edit.shape.aspect; val mw = MeasureSpec.getSize(w); val mh = MeasureSpec.getSize(h)
            val p = screen.layoutParams
            if (mw / a <= mh) { p.width = mw; p.height = (mw / a).toInt() } else { p.width = (mh * a).toInt(); p.height = mh }
            super.onMeasure(w, h)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (clip == null) return true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (path == null) { halt(); from = edit.viewAt(at) }
                    hint.visibility = Box.GONE; fingers = 0; settle(e)
                }
                MotionEvent.ACTION_POINTER_DOWN -> settle(e)
                MotionEvent.ACTION_POINTER_UP -> settle(e, e.actionIndex)
                MotionEvent.ACTION_MOVE -> move(e)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { from = null; if (path == null) { library.save(name, edit); refresh() } }
            }
            return true
        }

        private fun settle(e: MotionEvent, without: Int = -1) {
            val p = (0 until e.pointerCount).filter { it != without }
            fingers = p.size
            x = p.map { e.getX(it) }.average().toFloat(); y = p.map { e.getY(it) }.average().toFloat()
            if (fingers >= 2) {
                span = hypot(e.getX(p[1]) - e.getX(p[0]), e.getY(p[1]) - e.getY(p[0])); angle = atan2(e.getY(p[1]) - e.getY(p[0]), e.getX(p[1]) - e.getX(p[0]))
                leaning = false; turned = 0f
            }
        }

        private fun move(e: MotionEvent) {
            if (e.pointerCount != fingers || screen.width == 0) return
            var v = if (path != null) live else edit.viewAt(at)
            val nx = (0 until fingers).map { e.getX(it) }.average().toFloat(); val ny = (0 until fingers).map { e.getY(it) }.average().toFloat()
            v = v.dragged(((nx - x) / screen.width).toDouble(), ((ny - y) / screen.height).toDouble(), edit.shape.aspect)
            x = nx; y = ny
            if (fingers >= 2) {
                val s = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0)); val a = atan2(e.getY(1) - e.getY(0), e.getX(1) - e.getX(0))
                if (s > 10 && span > 10) v = v.copy(wide = v.wide - ln(s / span) * 1.8)
                var d = Math.toDegrees((a - angle).toDouble()).toFloat()
                if (d > 180) d -= 360; if (d < -180) d += 360
                turned += d
                // A pinch always twists a little, so wait until it's clearly meant
                if (!leaning && abs(turned) > 12) { leaning = true; d = 0f }
                if (leaning) v = v.copy(roll = v.roll - d)
                span = s; angle = a
            }
            point(v.held())
        }

        private fun point(v: View) {
            if (path != null) { live = v; preview?.show(edit.copy(view = v, keys = emptyList())); return }
            if (from != null) { remember(); from = null }
            edit = edit.aim(at, v); show()
        }
    }

    // ---------- choices ----------

    private fun remember() { past.addLast(edit); if (past.size > 100) past.removeFirst() }
    private fun set(e: Edit) { if (e == edit) return; remember(); edit = e; changed() }
    private fun changed() { library.save(name, edit); stage.requestLayout(); refresh() }

    private fun show() { preview?.show(edit); timeline.edit = edit; buttons() }

    private fun togglePoint() {
        halt()
        val k = edit.keyNear(at)
        stage.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        if (k != null) set(edit.withoutKey(k)) else {
            if (edit.keys.isEmpty()) hint("Now move along, and point the camera somewhere else. It glides between points.")
            set(edit.withKey(at, edit.viewAt(at)))
        }
    }

    private var drawn: List<Boolean>? = null
    private fun buttons() {
        val moving = path != null
        val near = edit.keyNear(at) != null
        // This runs for every frame while playing, so do nothing when nothing's different
        val now = listOf(moving, near, playing, past.isEmpty())
        if (now == drawn) return
        drawn = now
        play.text = if (playing && !moving) "Pause" else "Play"
        key.text = if (near) "Remove point" else "Add point"
        key.chosen(near)
        record.text = if (moving) "Stop" else "Record a move"
        record.background = pill(if (moving) Look.red else Look.raised); record.setTextColor(if (moving) Look.ink else Look.text)
        for (v in listOf(play, key, export)) { v.isEnabled = !moving; v.alpha = if (moving) 0.35f else 1f }
        undo.isEnabled = past.isNotEmpty() && !moving; undo.alpha = if (undo.isEnabled) 1f else 0.35f
        timeline.isEnabled = !moving
    }

    private fun refresh() {
        if (clip == null) return
        for ((n, t) in tabs) { t.setTextColor(if (n == panel) Look.sun else Look.quiet); t.isSelected = n == panel }
        options.removeAllViews()
        fun chip(s: String, on: Boolean, tap: () -> Unit) = options.addView(button(s) { if (path == null) { halt(); tap() } }.apply { chosen(on) },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4); marginEnd = dp(4) })
        val v = edit.viewAt(at)
        when (panel) {
            "Lens" -> for ((n, w) in listOf("Close" to 0.6, "Natural" to 1.0, "Wide" to 2.0, "Ultra" to 3.0, "Tiny planet" to 5.0))
                chip(n, abs(v.wide - w) < 0.05 && (w < 5 || v.tilt < -80)) {
                    set(edit.aim(at, v.copy(wide = w, tilt = if (w == 5.0) -90.0 else if (v.tilt < -80) 0.0 else v.tilt)))
                }
            "Shape" -> for (s in Edit.Shape.entries) chip(s.label, edit.shape == s) { set(edit.copy(shape = s)) }
            "Steady" -> for ((n, s) in listOf("Follow the camera" to Steady.FOLLOW, "Lock direction" to Steady.LOCK, "Off" to Steady.OFF))
                chip(n, edit.steady == s) { set(edit.copy(steady = s)) }
            "Trim" -> {
                chip("Start here", false) { if (at < edit.end - 300_000) set(edit.copy(start = at)) else hint("The start has to come before the end.") }
                chip("End here", false) { if (at > edit.start + 300_000) set(edit.copy(end = at)) else hint("The end has to come after the start.") }
                if (edit.start > 0 || edit.end < clip!!.duration) chip("Use it all", false) { set(edit.copy(start = 0, end = clip!!.duration)) }
            }
            "Join" -> {
                // The two lenses see near things from slightly different places; this lines them up again
                val label = words("", 13.5f, Look.quiet).apply { minWidth = dp(112) }
                fun name() { label.text = if (edit.near == 0.0) "Far away" else "Lined up at %.1f m".format(edit.near) }
                name(); options.addView(label)
                options.addView(SeekBar(this).apply {
                    max = 100; progress = if (edit.near == 0.0) 0 else (30 / edit.near).toInt().coerceIn(1, 100)
                    progressTintList = android.content.res.ColorStateList.valueOf(Look.sun); thumbTintList = progressTintList
                    contentDescription = "Line up the join for things this close"
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onStartTrackingTouch(s: SeekBar) { halt(); remember() }
                        override fun onProgressChanged(s: SeekBar, p: Int, mine: Boolean) { if (mine) { edit = edit.copy(near = if (p == 0) 0.0 else 30.0 / p); name(); show() } }
                        override fun onStopTrackingTouch(s: SeekBar) = library.save(name, edit)
                    })
                }, LinearLayout.LayoutParams(dp(210), dp(48)))
            }
        }
        show(); position()
    }

    private fun position() {
        timeline.at = at
        time.text = "${clock(at, true)} / ${clock(clip?.duration ?: 0)}"
        buttons()
    }

    private val hideHint = Runnable { hint.visibility = Box.GONE }
    private fun hint(s: String) { hint.text = s; hint.visibility = Box.VISIBLE; hint.removeCallbacks(hideHint); hint.postDelayed(hideHint, 5000) }

    // ---------- playing ----------

    private fun go(t: Long) { at = t; preview?.seek(t); position(); if (panel == "Lens") refresh() }

    private fun start() {
        val p = preview ?: return
        if (at >= edit.end - 100_000 || at < edit.start) at = edit.start
        playing = true; p.play(at); buttons()
    }

    private fun startMove() {
        halt()
        live = edit.viewAt(at)
        path = ArrayList()
        hint("Point the camera while it plays. Tap Stop when you're done.")
        preview?.show(edit.copy(view = live, keys = emptyList()))
        start()
    }

    private fun halt() {
        val was = playing; playing = false
        if (was) preview?.pause()
        path?.let { p ->
            path = null
            if (p.size > 1) set(edit.recorded(p)) else refresh()
            if (p.size > 1) hint("Got it. Play it back, or undo to try again.")
        }
        if (was) { preview?.seek(at); buttons(); if (panel == "Lens") refresh() }
    }

    override fun moved(at: Long) {
        if (!playing) return
        this.at = at
        path?.let { p -> if (p.isEmpty() || at - p.last().at >= 100_000) p += Key(at, live) }
        position()
    }

    override fun stopped() { halt() }

    override fun failed(why: String) { if (!isDestroyed) { playing = false; path = null; buttons(); hint(why) } }

    // ---------- exporting ----------

    private fun chooseExport() {
        halt()
        val sizes = listOf(1080, 1440, 2160).map { it to edit.shape.size(it) }
        AlertDialog.Builder(this).setTitle("Export ${clock(edit.end - edit.start)}")
            .setItems(sizes.map { (s, p) -> "${if (s == 2160) "4K" else "${s}p"}   ${p.first} × ${p.second}" }.toTypedArray()) { _, i ->
                val c = clip ?: return@setItems
                if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED && android.os.Build.VERSION.SDK_INT >= 33)
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
                // Give the video chip back so the export has all of it
                preview?.close(); preview = null
                Export.start(this, Export.Job(c, edit, sizes[i].first, "Swivel $name"))
                export(true)
            }.show()
    }

    private fun export(@Suppress("UNUSED_PARAMETER") mine: Boolean) { Export.watcher = { if (!isDestroyed) exportState(it) }; exportState(Export.state) }

    private fun exportState(s: Export.State) {
        when (s) {
            is Export.State.Going -> {
                val left = s.left?.let { if (it > 90) "About ${(it + 30) / 60} minutes left" else "About $it seconds left" } ?: "Getting going"
                cover("Exporting ${(s.done * 100).toInt()}%", s.done, left + "\nYou can switch apps while it works.", "Cancel" to { Export.worker?.stop = true })
            }
            is Export.State.Done -> cover("Saved to your gallery", 1f, "It took ${if (s.took > 90) "${(s.took + 30) / 60} minutes" else "${s.took} seconds"}.",
                "Open in Snippy" to { send(s.video, SNIPPY) }, "Share" to { send(s.video, null) }, "Keep editing" to { back() })
            is Export.State.Failed -> cover("That didn't work", null, s.why, "Keep editing" to { back() })
            Export.State.Idle -> back()
        }
    }

    private fun back() {
        Export.watcher = null
        if (Export.state !is Export.State.Going) Export.state = Export.State.Idle
        uncover()
        val c = clip ?: return
        if (preview == null) preview = Preview(applicationContext, c, this).also {
            if (screen.holder.surface.isValid) it.screen(screen.holder.surface, screen.width, screen.height)
        }
        refresh(); preview?.seek(at)
    }

    private fun send(video: Uri, to: String?) {
        val i = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, video).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = ClipData.newRawUri("", video)
        startActivity(if (to != null) i.setPackage(to) else Intent.createChooser(i, null))
    }

    private var coverFor = ""
    private fun cover(title: String, done: Float?, detail: String = "", vararg does: Pair<String, () -> Unit>) {
        val kind = does.joinToString { it.first } + (done == null)
        val old = cover
        if (old != null && kind == coverFor) {
            old.findViewWithTag<TextView>("title").text = title; old.findViewWithTag<TextView>("detail").text = detail
            old.findViewWithTag<ProgressBar>("bar")?.progress = ((done ?: 0f) * 1000).toInt()
            return
        }
        uncover(); coverFor = kind
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Look.ink); setPadding(dp(40), 0, dp(40), 0); isClickable = true
            addView(words(title, 24f, bold = true).apply { tag = "title"; gravity = Gravity.CENTER })
            if (done != null && done < 1) addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                tag = "bar"; max = 1000; progress = (done * 1000).toInt(); progressTintList = android.content.res.ColorStateList.valueOf(Look.sun)
            }, LinearLayout.LayoutParams(-1, dp(28)).apply { topMargin = dp(10) })
            addView(words(detail, 15f, Look.quiet).apply { tag = "detail"; gravity = Gravity.CENTER; setPadding(0, dp(8), 0, dp(20)); setLineSpacing(0f, 1.2f) })
            does.filter { it.first != "Open in Snippy" || packageManager.getLaunchIntentForPackage(SNIPPY) != null }.forEachIndexed { i, (n, f) ->
                addView(button(n, i == 0 && n != "Cancel", f), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            }
        }
        cover = c; root.addView(c, FrameLayout.LayoutParams(-1, -1))
    }

    private fun uncover() { cover?.let { root.removeView(it) }; cover = null }

    override fun onPause() { super.onPause(); if (clip != null) { halt(); library.save(name, edit) } }
    override fun onDestroy() { super.onDestroy(); preview?.close(); if (isFinishing) Export.watcher = null }

    private companion object { const val SNIPPY = "com.wellsey001.snippy" }
}
