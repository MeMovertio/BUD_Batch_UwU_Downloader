package com.adham.batchdl

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.*
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var links: EditText
    private lateinit var mp3: RadioButton
    private lateinit var start: Button
    private lateinit var cancel: Button
    private lateinit var retry: Button
    private lateinit var quality: Spinner
    private lateinit var bar: ProgressBar
    private lateinit var log: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        links = EditText(this).apply {
            hint = "Paste video links from any site, one per line"
            minLines = 6
            maxLines = 10
        }
        mp3 = RadioButton(this).apply { text = "MP3"; id = 1 }
        val mp4 = RadioButton(this).apply { text = "MP4"; id = 2 }
        val format = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(mp3); addView(mp4); check(1)
        }
        start = Button(this).apply { text = "Preparing…"; isEnabled = false; setOnClickListener { run() } }
        quality = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("High: 1080p / 320 kbps", "Medium: 720p / 192 kbps", "Low: 360p / 128 kbps"))
        }
        cancel = Button(this).apply {
            text = "Cancel"
            setOnClickListener { startService(Intent(this@MainActivity, DownloadService::class.java).setAction("cancel")) }
        }
        retry = Button(this).apply {
            text = "Retry failed"
            setOnClickListener {
                download(DownloadService.failedUrls.toList(), DownloadService.lastAudio, DownloadService.lastQuality)
            }
        }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        log = TextView(this).apply { setTextIsSelectable(true) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
            listOf(links, format, quality, start, cancel, retry, bar, log).forEach { addView(it) }
        }
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(column) })
        onNewIntent(intent)

        if (DownloadService.running) ready = true
        else thread {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                say("Updating yt-dlp…")
                updateDownloader()
                try {
                    val check = YoutubeDLRequest(emptyList<String>()).addOption("--version")
                    say("yt-dlp ${YoutubeDL.getInstance().execute(check).out.trim()}")
                } catch (e: Exception) { say("Could not read the yt-dlp version: ${e.message}") }
                say("Ready. Files go to Download/BatchDL")
                runOnUiThread { ready = true; refresh() }
            } catch (e: Exception) { say("Startup failed: ${e.message}") }
        }
    }

    // First the library's updater, then a direct download if that fails
    private fun updateDownloader() {
        try {
            YoutubeDL.getInstance().updateYoutubeDL(applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
            return
        } catch (e: Exception) { say("Normal update failed (${e.cause?.message ?: e.message}), trying direct download…") }
        val target = File(noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp")
        val temp = File(cacheDir, "yt-dlp.new")
        for (attempt in 1..3) {
            try {
                val link = URL("https://github.com/yt-dlp/yt-dlp-nightly-builds/releases/latest/download/yt-dlp")
                val connection = link.openConnection().apply { connectTimeout = 20000; readTimeout = 30000 }
                connection.getInputStream().use { input -> temp.outputStream().use { input.copyTo(it) } }
                check(temp.length() > 1_000_000) { "incomplete file" }
                temp.copyTo(target, overwrite = true)
                temp.delete()
                say("yt-dlp updated")
                return
            } catch (e: Exception) { say("Attempt $attempt failed: ${e.message}") }
        }
        say("WARNING: yt-dlp is out of date, downloads may fail. Check your connection and reopen BUD.")
    }

    // Links shared from other apps get added to the list
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(Intent.EXTRA_TEXT)?.let { links.append("$it\n") }
    }

    private var ready = false

    private fun say(s: String) = DownloadService.say(s)

    private fun refresh() {
        log.text = DownloadService.log
        bar.progress = DownloadService.percent
        cancel.visibility = if (DownloadService.running) View.VISIBLE else View.GONE
        retry.visibility = if (ready && !DownloadService.running && DownloadService.failedUrls.isNotEmpty()) View.VISIBLE else View.GONE
        start.isEnabled = ready && !DownloadService.running
        start.text = if (DownloadService.running) "Downloading…" else if (ready) "Download all" else "Preparing…"
    }

    override fun onStart() {
        super.onStart()
        DownloadService.onChange = { refresh() }
        refresh()
    }

    override fun onStop() {
        DownloadService.onChange = null
        super.onStop()
    }

    private fun run() {
        val urls = Regex("https?://\\S+").findAll(links.text).map { it.value }.distinct().toList()
        if (urls.isEmpty()) { say("No links found"); return }
        download(urls, mp3.isChecked, quality.selectedItemPosition)
    }

    private fun download(urls: List<String>, audio: Boolean, level: Int) {
        start.isEnabled = false
        retry.visibility = View.GONE
        startForegroundService(Intent(this, DownloadService::class.java)
            .putStringArrayListExtra("urls", ArrayList(urls))
            .putExtra("audio", audio)
            .putExtra("quality", level))
    }
}
