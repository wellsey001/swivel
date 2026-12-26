package com.wellsey.swivel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import kotlin.concurrent.thread

/** The export that's going on, if there is one. It carries on with the screen off or another app open. */
object Export {
    sealed class State {
        data object Idle : State()
        data class Going(val done: Float, val left: Int?) : State()
        data class Done(val video: Uri, val took: Int) : State()
        data class Failed(val why: String) : State()
    }

    class Job(val clip: Clip, val edit: Edit, val short: Int, val name: String)

    var state: State = State.Idle
        set(v) { field = v; watcher?.invoke(v) }
    var watcher: ((State) -> Unit)? = null
    var job: Job? = null
    @Volatile var worker: Exporter? = null

    fun start(ctx: Context, j: Job) {
        if (state is State.Going) return
        job = j; state = State.Going(0f, null)
        ctx.startForegroundService(Intent(ctx, ExportService::class.java))
    }
}

class ExportService : Service() {
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val notes = getSystemService(NotificationManager::class.java)
        notes.createNotificationChannel(NotificationChannel("export", "Exports", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, note(0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val job = Export.job
        if (job == null) { stopSelf(); return START_NOT_STICKY }
        Export.job = null
        val awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "swivel:export")
        thread(name = "export") {
            awake.acquire(3 * 3600_000L)
            val began = System.nanoTime()
            fun seconds() = ((System.nanoTime() - began) / 1_000_000_000).toInt()
            var file: Uri? = null
            val end = try {
                val at = contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "${job.name}.mp4"); put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Swivel"); put(MediaStore.Video.Media.IS_PENDING, 1)
                }) ?: throw Trouble("There's nowhere to save the video.")
                file = at
                val work = Exporter(this, job.clip, job.edit, job.short); Export.worker = work
                var shown = -1
                contentResolver.openFileDescriptor(at, "rw")!!.use { fd ->
                    work.run(fd) { p ->
                        val now = (p * 200).toInt()
                        if (now != shown) {
                            shown = now
                            val left = if (p > 0.04f) (seconds() / p * (1 - p)).toInt() + 1 else null
                            main.post { Export.state = Export.State.Going(p, left) }
                            if (now % 4 == 0) notes.notify(1, note((p * 100).toInt()))
                        }
                    }
                }
                contentResolver.update(at, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                Export.State.Done(at, seconds())
            } catch (e: Throwable) {
                file?.let { runCatching { contentResolver.delete(it, null, null) } }
                when (e) {
                    is Stopped -> Export.State.Idle
                    is Trouble -> Export.State.Failed(e.message!!)
                    else -> Export.State.Failed("The export stopped: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            Export.worker = null
            if (awake.isHeld) awake.release()
            main.post { Export.state = end; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        }
        return START_NOT_STICKY
    }

    private fun note(percent: Int): Notification = Notification.Builder(this, "export")
        .setSmallIcon(R.drawable.ic_notify).setContentTitle("Exporting your video").setContentText("$percent%")
        .setProgress(100, percent, percent == 0).setOngoing(true).setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE))
        .build()
}
