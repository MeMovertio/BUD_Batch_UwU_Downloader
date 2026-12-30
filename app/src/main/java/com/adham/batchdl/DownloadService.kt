package com.adham.batchdl

import android.app.*
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import android.provider.MediaStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import kotlin.concurrent.thread

class DownloadService : Service() {
    companion object {
        val log = StringBuilder()
        @Volatile var running = false
        @Volatile var percent = 0
        @Volatile var cancelled = false
        // What "Retry failed" needs
        val failedUrls = mutableListOf<String>()
        var lastAudio = true
        var lastQuality = 0
        var onChange: (() -> Unit)? = null
        private val main = Handler(Looper.getMainLooper())

        fun changed() { main.post { onChange?.invoke() } }
        fun say(s: String) { main.post { log.append("$s\n"); onChange?.invoke() } }
    }

    private var song = ""
    private var lastUpdate = 0L
    private val manager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "cancel") {
            if (running) {
                cancelled = true
                YoutubeDL.getInstance().destroyProcessById("bud")
                say("Cancelling…")
            } else stopSelf()
            return START_NOT_STICKY
        }
        val urls = intent?.getStringArrayListExtra("urls")
        if (urls == null || running) { if (!running) stopSelf(); return START_NOT_STICKY }
        val audio = intent.getBooleanExtra("audio", true)
        val quality = intent.getIntExtra("quality", 0)
        cancelled = false
        failedUrls.clear()
        lastAudio = audio
        lastQuality = quality
        manager.createNotificationChannel(NotificationChannel("dl", "Downloads", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, note("Starting…", "BUD", 0, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        running = true
        changed()
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bud:dl")
        lock.acquire(6 * 60 * 60 * 1000L)
        thread {
            var summary = "Stopped"
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
            var saved = 0
            var failed = 0
            for ((i, url) in urls.withIndex()) {
                if (cancelled) break
                say("[${i + 1}/${urls.size}] $url")
                song = "Link ${i + 1}"
                progress(0, "", i + 1, urls.size)
                val dir = File(cacheDir, "job").apply { deleteRecursively(); mkdirs() }
                // If YouTube refuses one player client (403), try the next one
                val clients: List<String?> = if ("youtube.com" in url || "youtu.be" in url)
                    listOf("default,-web,-web_safari,-web_embedded", "android_vr", "tv", "ios", "mweb")
                else listOf(null)
                for ((n, client) in clients.withIndex()) {
                    try {
                        val req = YoutubeDLRequest(url)
                        req.addOption("-o", "${dir.absolutePath}/%(title).150B [%(id)s].%(ext)s")
                        req.addOption("--ignore-errors")
                        req.addOption("--no-cache-dir")
                        req.addOption("--force-ipv4")
                        if (client != null) req.addOption("--extractor-args", "youtube:player_client=$client")
                        if (audio) {
                            req.addOption("-x")
                            req.addOption("--audio-format", "mp3")
                            req.addOption("--audio-quality", listOf("320K", "192K", "128K")[quality])
                        } else {
                            val h = listOf(1080, 720, 360)[quality]
                            req.addOption("-f", "bv*[vcodec^=avc1][height<=$h]+ba[ext=m4a]/b[ext=mp4][height<=$h]/bv*[height<=$h]+ba/b")
                            req.addOption("--merge-output-format", "mp4")
                            req.addOption("--remux-video", "mp4")
                        }
                        YoutubeDL.getInstance().execute(req, "bud") { p, _, line ->
                            progress(p.toInt(), line, i + 1, urls.size)
                        }
                        break
                    } catch (e: Exception) {
                        if (cancelled) break
                        if (n < clients.lastIndex) say("Failed, retrying another way (${n + 2}/${clients.size})…")
                        else { failed++; failedUrls.add(url); say("Error: ${e.message?.takeLast(300)}") }
                    }
                }
                // Save whatever finished, even if part of a playlist failed
                val ext = if (audio) "mp3" else "mp4"
                dir.listFiles()?.filter { it.extension == ext && !Regex(""".*\.(temp|f\d+)\.\w+$""").matches(it.name) }?.forEach {
                    try { save(it, audio); saved++; say("Saved ${it.name}") }
                    catch (e: Exception) { say("Could not save ${it.name}: ${e.message}") }
                }
                dir.deleteRecursively()
            }
            summary = "$saved file(s) saved, $failed link(s) with errors"
            if (cancelled) summary = "Cancelled, $saved file(s) saved"
            say("Done: $summary")
            } catch (e: Exception) {
                say("Error: ${e.message}")
            } finally {
                if (lock.isHeld) lock.release()
                running = false
                percent = 0
                stopForeground(STOP_FOREGROUND_REMOVE)
                manager.notify(2, note("Downloads finished", summary, 0, false))
                changed()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    // Android 15 limits how long this kind of service may run
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }

    private fun progress(p: Int, line: String, index: Int, total: Int) {
        var fresh = p == 0
        if ("Destination: " in line) {
            song = line.substringAfter("Destination: ").substringAfterLast('/').substringBeforeLast(" [")
            fresh = true
        }
        val now = SystemClock.elapsedRealtime()
        if (!fresh && now - lastUpdate < 700) return
        lastUpdate = now
        percent = p.coerceIn(0, 100)
        manager.notify(1, note(song, "Link $index of $total · $percent%", percent, true))
        changed()
    }

    private fun note(title: String, text: String, p: Int, active: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(this, "dl")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(active)
            .setOnlyAlertOnce(true)
        if (active) {
            b.setProgress(100, p, false)
            val stop = PendingIntent.getService(this, 1,
                Intent(this, DownloadService::class.java).setAction("cancel"), PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Cancel", stop).build())
        }
        return b.build()
    }

    private fun save(file: File, audio: Boolean) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, if (audio) "audio/mpeg" else "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/BatchDL")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore refused the file")
        contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
    }
}
