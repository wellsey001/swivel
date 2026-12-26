package com.wellsey.swivel

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Finds recordings in the folders that have been added, and keeps their edits. */
class Library(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("library", Context.MODE_PRIVATE)

    var folders: List<String>
        get() = prefs.getStringSet("folders", emptySet())!!.toList()
        private set(v) = prefs.edit().putStringSet("folders", v.toSet()).apply()

    private var files: List<String>
        get() = prefs.getStringSet("files", emptySet())!!.toList()
        set(v) = prefs.edit().putStringSet("files", v.toSet()).apply()

    fun addFolder(tree: Uri) {
        ctx.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        folders = folders + tree.toString()
    }

    fun addFiles(uris: List<Uri>) {
        for (u in uris) runCatching { ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        files = files + uris.map { it.toString() }
    }

    fun forgetAll() {
        for (p in ctx.contentResolver.persistedUriPermissions) runCatching { ctx.contentResolver.releasePersistableUriPermission(p.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        folders = emptyList(); files = emptyList()
    }

    /** Slow: call it off the main thread. Folders that aren't there, such as an unplugged camera, are passed over. */
    fun recordings(): List<Recording<Uri>> {
        val found = ArrayList<Pair<String, Uri>>()
        for (f in folders) runCatching { val t = Uri.parse(f); look(t, DocumentsContract.getTreeDocumentId(t), 0, found) }
        for (f in files) runCatching {
            val u = Uri.parse(f)
            ctx.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) found += it.getString(0) to u }
        }
        return Names.group(found)
    }

    private fun look(tree: Uri, folder: String, depth: Int, found: MutableList<Pair<String, Uri>>) {
        val inside = ArrayList<String>()
        ctx.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder),
            arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE), null, null, null)?.use {
            while (it.moveToNext()) {
                if (it.getString(2) == Document.MIME_TYPE_DIR) inside += it.getString(0)
                else found += (it.getString(1) ?: continue) to DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0))
            }
        }
        if (depth < 3) for (f in inside) look(tree, f, depth + 1, found)
    }

    // ---------- little pictures ----------

    /** A flat picture from the recording, facing the way the camera did. Slow the first time. */
    fun thumb(r: Recording<Uri>): Bitmap? {
        val saved = File(ctx.cacheDir, "thumb-${r.id}.jpg")
        if (saved.exists()) return BitmapFactory.decodeFile(saved.path)
        val made = runCatching { makeThumb(r) }.getOrNull() ?: return null
        runCatching { saved.outputStream().use { made.compress(Bitmap.CompressFormat.JPEG, 88, it) } }
        return made
    }

    private fun makeThumb(r: Recording<Uri>): Bitmap? {
        val t = Clip.telemetry(ctx, r.main, true)
        val lens = (t.lenses ?: Lens.guess())[0]
        val turn = Motion(t).toCamera(0, Steady.OFF)
        val get = MediaMetadataRetriever()
        val frame = try {
            Files.open(ctx, r.small ?: r.main).use { get.setDataSource(it.fileDescriptor) }
            val long = get.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            get.getScaledFrameAtTime(long * 1000 / 3, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 1024, 1024)
        } finally { get.release() } ?: return null
        val src = frame.copy(Bitmap.Config.ARGB_8888, false)
        val wide = if (src.width > src.height * 1.5) src.width / 2 else src.width
        val px = IntArray(src.width * src.height); src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
        val w = 320; val h = 180; val out = IntArray(w * h)
        val view = View(wide = 2.0)
        for (y in 0 until h) for (x in 0 until w) {
            val p = lens.land(lens.turn * (turn * view.look((x + 0.5) / w, (y + 0.5) / h, w.toDouble() / h)))
            val sx = (p[0] * wide).toInt().coerceIn(0, wide - 1); val sy = (p[1] * src.height).toInt().coerceIn(0, src.height - 1)
            out[y * w + x] = px[sy * src.width + sx]
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    // ---------- edits ----------

    private fun saved(id: String) = File(File(ctx.filesDir, "edits").apply { mkdirs() }, "$id.json")

    fun edited(id: String) = saved(id).exists()

    fun save(id: String, e: Edit) {
        fun put(v: View) = JSONObject().put("pan", v.pan).put("tilt", v.tilt).put("roll", v.roll).put("wide", v.wide)
        val o = JSONObject().put("start", e.start).put("end", e.end).put("shape", e.shape.name).put("steady", e.steady.name)
            .put("near", e.near).put("view", put(e.view)).put("keys", JSONArray(e.keys.map { put(it.view).put("at", it.at) }))
        val f = saved(id); val t = File(f.path + ".new")
        t.writeText(o.toString()); t.renameTo(f)
    }

    fun load(id: String, duration: Long): Edit {
        val fresh = Edit(0, duration)
        return runCatching {
            fun get(o: JSONObject) = View(o.getDouble("pan"), o.getDouble("tilt"), o.getDouble("roll"), o.getDouble("wide")).held()
            val o = JSONObject(saved(id).readText())
            val keys = o.getJSONArray("keys").let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { Key(it.getLong("at"), get(it)) } }
            val end = o.getLong("end").coerceIn(1, duration)
            Edit(o.getLong("start").coerceIn(0, end - 1), end, Edit.Shape.valueOf(o.getString("shape")), Steady.valueOf(o.getString("steady")),
                o.getDouble("near"), get(o.getJSONObject("view")), keys.distinctBy { it.at }.sortedBy { it.at })
        }.getOrDefault(fresh)
    }
}
