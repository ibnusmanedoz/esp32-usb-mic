package com.kashmoni.mic

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_PICK = 101
        private const val REQ_PERM = 102
        private const val SEP = "\u001f"
    }

    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())
    private val audioManager: AudioManager by lazy { getSystemService(AudioManager::class.java) }

    /** picked files: name to uri string */
    private val queue = mutableListOf<Pair<String, String>>()
    private var curIndex = -1
    private var player: MediaPlayer? = null
    private var libPlayer: MediaPlayer? = null
    private var seeking = false
    private var tickCount = 0
    private var lastLibSig = ""

    private lateinit var tvStatus: TextView
    private lateinit var tvNow: TextView
    private lateinit var tvTime: TextView
    private lateinit var tvRoute: TextView
    private lateinit var sbPlay: SeekBar
    private lateinit var btnPick: Button
    private lateinit var btnPlayPause: Button
    private lateinit var btnPlayStop: Button
    private lateinit var llFiles: LinearLayout
    private lateinit var meter: LevelMeterView
    private lateinit var tvRecTime: TextView
    private lateinit var tvRecRoute: TextView
    private lateinit var btnRec: Button
    private lateinit var btnRecPause: Button
    private lateinit var btnRecStop: Button
    private lateinit var llRecs: LinearLayout

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateStatus()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            updateStatus()
            updateRecordingUi()
            updatePlaybackUi()
            tickCount++
            if (tickCount % 10 == 0) refreshLibrary()
            handler.postDelayed(this, 150)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // Edge-to-edge: keep content clear of the status bar, nav bar and punch-hole cutout.
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        prefs = getSharedPreferences("mic", MODE_PRIVATE)

        tvStatus = findViewById(R.id.tvStatus)
        tvNow = findViewById(R.id.tvNow)
        tvTime = findViewById(R.id.tvTime)
        tvRoute = findViewById(R.id.tvRoute)
        sbPlay = findViewById(R.id.sbPlay)
        btnPick = findViewById(R.id.btnPick)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnPlayStop = findViewById(R.id.btnPlayStop)
        llFiles = findViewById(R.id.llFiles)
        meter = findViewById(R.id.meter)
        tvRecTime = findViewById(R.id.tvRecTime)
        tvRecRoute = findViewById(R.id.tvRecRoute)
        btnRec = findViewById(R.id.btnRec)
        btnRecPause = findViewById(R.id.btnRecPause)
        btnRecStop = findViewById(R.id.btnRecStop)
        llRecs = findViewById(R.id.llRecs)

        loadQueue()
        refreshFiles()

        btnPick.setOnClickListener { pickFiles() }
        btnPlayPause.setOnClickListener { togglePlayPause() }
        btnPlayStop.setOnClickListener { stopPlayback() }

        btnRec.setOnClickListener { requestStartRecording() }
        btnRecPause.setOnClickListener {
            when (RecorderService.state) {
                1 -> sendRecAction(RecorderService.ACTION_PAUSE)
                2 -> sendRecAction(RecorderService.ACTION_RESUME)
            }
        }
        btnRecStop.setOnClickListener {
            sendRecAction(RecorderService.ACTION_STOP)
            handler.postDelayed({ refreshLibrary() }, 400)
        }

        sbPlay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(seekBar: SeekBar?) { seeking = true }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seeking = false
                val p = player
                if (p != null && seekBar != null) {
                    try {
                        p.seekTo(seekBar.progress)
                    } catch (_: Exception) {
                    }
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        registerReceiver(usbReceiver, f)
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
        super.onPause()
    }

    override fun onDestroy() {
        try {
            player?.release()
        } catch (_: Exception) {
        }
        try {
            libPlayer?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ status

    private fun usbSink(): AudioDeviceInfo? {
        val devices = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Exception) {
            return null
        }
        return devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }
    }

    private fun usbSource(): AudioDeviceInfo? {
        val devices = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (_: Exception) {
            return null
        }
        return devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }
    }

    private fun updateStatus() {
        val src = usbSource()
        val sink = usbSink()
        tvStatus.text = when {
            src != null && sink != null ->
                "Board connected ✓  mic in + speaker out (${src.productName})"
            src != null ->
                "Board connected ✓  in: ${src.productName}  (no speaker out — old firmware?)"
            sink != null ->
                "USB audio out: ${sink.productName}  (no mic input)"
            else ->
                "Board: not connected — plug the ESP32-S3 into the USB-C port"
        }
    }

    // ------------------------------------------------------------ play on board

    private fun loadQueue() {
        queue.clear()
        val raw = prefs.getString("queue", "") ?: ""
        if (raw.isNotEmpty()) {
            for (line in raw.split("\n")) {
                val parts = line.split(SEP)
                if (parts.size == 2) queue.add(parts[0] to parts[1])
            }
        }
    }

    private fun saveQueue() {
        val raw = queue.joinToString("\n") { it.first + SEP + it.second }
        prefs.edit().putString("queue", raw).apply()
    }

    private fun queryName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrEmpty()) return n
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment ?: "audio"
    }

    private fun pickFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            startActivityForResult(i, REQ_PICK)
        } catch (e: Exception) {
            Toast.makeText(this, "No file picker found", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (k in 0 until clip.itemCount) clip.getItemAt(k).uri?.let { uris.add(it) }
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        val firstNew = queue.size
        for (u in uris) {
            try {
                contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            queue.add(queryName(u) to u.toString())
        }
        saveQueue()
        refreshFiles()
        if (firstNew < queue.size) playIndex(firstNew)
    }

    private fun refreshFiles() {
        llFiles.removeAllViews()
        if (queue.isEmpty()) {
            val tv = TextView(this)
            tv.text = "No files yet — tap “Add audio files”."
            tv.setTextColor(0xFF9DB89D.toInt())
            tv.textSize = 13f
            tv.setPadding(8, 10, 8, 10)
            llFiles.addView(tv)
            return
        }
        queue.forEachIndexed { i, item ->
            val tv = TextView(this)
            tv.text = (if (i == curIndex) "▶  " else "     ") + item.first
            tv.setTextColor(if (i == curIndex) 0xFF7CFF6B.toInt() else 0xFFE8F5E9.toInt())
            tv.textSize = 14f
            tv.setPadding(8, 22, 8, 22)
            tv.setOnClickListener { playIndex(i) }
            tv.setOnLongClickListener {
                AlertDialog.Builder(this)
                    .setTitle(item.first)
                    .setItems(arrayOf("Remove from list")) { _, _ ->
                        if (i == curIndex) stopPlayback()
                        queue.removeAt(i)
                        if (curIndex == i) curIndex = -1 else if (i < curIndex) curIndex--
                        saveQueue()
                        refreshFiles()
                    }
                    .show()
                true
            }
            llFiles.addView(tv)
        }
    }

    private fun playIndex(i: Int) {
        if (i !in queue.indices) return
        releasePlayer()
        curIndex = i
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setDataSource(this, Uri.parse(queue[i].second))
            mp.setOnPreparedListener { p ->
                routeToBoard(p)
                p.start()
                tvNow.text = "Playing: " + queue[i].first
                btnPlayPause.isEnabled = true
                btnPlayStop.isEnabled = true
                btnPlayPause.text = "Pause"
            }
            mp.setOnCompletionListener {
                if (curIndex + 1 < queue.size) {
                    playIndex(curIndex + 1)
                } else {
                    stopPlayback()
                }
            }
            mp.setOnErrorListener { _, _, _ ->
                tvNow.text = "Cannot play: " + queue[i].first
                btnPlayPause.isEnabled = false
                btnPlayStop.isEnabled = false
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            tvNow.text = "Cannot play: " + queue[i].first
            mp.release()
            return
        }
        player = mp
        tvNow.text = "Loading: " + queue[i].first
        refreshFiles()
    }

    private fun routeToBoard(mp: MediaPlayer) {
        val sink = usbSink()
        if (sink != null) {
            val ok = try {
                mp.setPreferredDevice(sink)
            } catch (_: Exception) {
                false
            }
            tvRoute.text = if (ok) "Output → ${sink.productName} (board) → mic" else "Could not select the USB output"
        } else {
            tvRoute.text = "No USB audio output — playing on the phone speaker instead"
        }
    }

    private fun togglePlayPause() {
        val p = player ?: return
        try {
            if (p.isPlaying) {
                p.pause()
                btnPlayPause.text = "Play"
            } else {
                p.start()
                btnPlayPause.text = "Pause"
            }
        } catch (_: Exception) {
        }
    }

    private fun stopPlayback() {
        releasePlayer()
        curIndex = -1
        btnPlayPause.text = "Play"
        btnPlayPause.isEnabled = false
        btnPlayStop.isEnabled = false
        tvNow.text = "Nothing playing"
        tvRoute.text = ""
        sbPlay.progress = 0
        tvTime.text = "0:00 / 0:00"
        refreshFiles()
    }

    private fun releasePlayer() {
        val p = player ?: return
        player = null
        try {
            p.stop()
        } catch (_: Exception) {
        }
        try {
            p.release()
        } catch (_: Exception) {
        }
    }

    private fun updatePlaybackUi() {
        val p = player ?: return
        try {
            val dur = p.duration
            val pos = p.currentPosition
            if (dur > 0) {
                sbPlay.max = dur
                if (!seeking) sbPlay.progress = pos
                tvTime.text = fmt(pos.toLong()) + " / " + fmt(dur.toLong())
            }
            val dev = p.routedDevice
            if (dev != null && dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                dev != null && (dev.type == AudioDeviceInfo.TYPE_USB_DEVICE || dev.type == AudioDeviceInfo.TYPE_USB_ACCESSORY)
            ) {
                tvRoute.text = "Output → ${dev.productName} (board) → mic"
            }
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- recording

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestStartRecording() {
        if (!hasMicPermission()) {
            requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS),
                REQ_PERM
            )
            return
        }
        val i = Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_START)
        ContextCompat.startForegroundService(this, i)
        handler.postDelayed({ refreshLibrary() }, 600)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            if (hasMicPermission()) requestStartRecording()
            else Toast.makeText(this, "Microphone permission is needed to record", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendRecAction(action: String) {
        val i = Intent(this, RecorderService::class.java).setAction(action)
        try {
            startService(i)
        } catch (_: Exception) {
        }
    }

    private fun updateRecordingUi() {
        val st = RecorderService.state
        meter.peakDb = RecorderService.peakDb
        meter.rmsDb = RecorderService.rmsDb
        meter.invalidate()
        tvRecTime.text = String.format(Locale.US, "%02d:%02d", RecorderService.elapsedMs / 60000, (RecorderService.elapsedMs / 1000) % 60)
        tvRecRoute.text = if (st == 0) "Input: —" else "Input: " + RecorderService.routed.ifEmpty { "…" }
        btnRec.isEnabled = st == 0
        btnRec.text = if (st == 0) "Record" else "Recording…"
        btnRecPause.isEnabled = st != 0
        btnRecPause.text = if (st == 2) "Resume" else "Pause"
        btnRecStop.isEnabled = st != 0
    }

    // ---------------------------------------------------------------- library

    private fun refreshLibrary() {
        val dir = RecorderService.recDir(this)
        val files = dir.listFiles { f -> f.isFile && f.name.lowercase().endsWith(".wav") }?.toMutableList() ?: mutableListOf()
        files.sortByDescending { it.lastModified() }
        val sig = files.joinToString("|") { it.name + ":" + it.length() + ":" + it.lastModified() }
        if (sig == lastLibSig) return
        lastLibSig = sig

        llRecs.removeAllViews()
        if (files.isEmpty()) {
            val tv = TextView(this)
            tv.text = "No recordings yet."
            tv.setTextColor(0xFF9DB89D.toInt())
            tv.textSize = 13f
            tv.setPadding(8, 10, 8, 10)
            llRecs.addView(tv)
            return
        }
        for (f in files) {
            val tv = TextView(this)
            tv.text = "${f.name}\n${fmt(fileDurationMs(f))}  ·  ${String.format(Locale.US, "%.1f MB", f.length() / 1048576.0)}"
            tv.setTextColor(0xFFE8F5E9.toInt())
            tv.textSize = 14f
            tv.setPadding(8, 18, 8, 18)
            tv.setOnClickListener { playLibrary(f) }
            tv.setOnLongClickListener {
                AlertDialog.Builder(this)
                    .setTitle(f.name)
                    .setItems(arrayOf("Play on phone", "Share", "Rename", "Delete")) { _, which ->
                        when (which) {
                            0 -> playLibrary(f)
                            1 -> shareFile(f)
                            2 -> renameFile(f)
                            3 -> deleteFile(f)
                        }
                    }
                    .show()
                true
            }
            llRecs.addView(tv)
        }
    }

    private fun fileDurationMs(f: File): Long {
        val data = (f.length() - 44).coerceAtLeast(0)
        return data * 1000L / (RecorderService.SAMPLE_RATE * 2L)
    }

    private fun playLibrary(f: File) {
        try {
            libPlayer?.release()
        } catch (_: Exception) {
        }
        libPlayer = null
        try {
            val mp = MediaPlayer()
            mp.setDataSource(f.absolutePath)
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setOnCompletionListener { it.release() }
            mp.prepare()
            mp.start()
            libPlayer = mp
            Toast.makeText(this, "Playing: " + f.name, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot play recording", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareFile(f: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "audio/x-wav"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, "Share " + f.name))
        } catch (e: Exception) {
            Toast.makeText(this, "Share failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renameFile(f: File) {
        val et = EditText(this)
        et.setText(f.name)
        et.setSelection(et.text.length)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(this)
        box.setPadding(pad, pad / 2, pad, 0)
        box.addView(et)
        AlertDialog.Builder(this)
            .setTitle("Rename recording")
            .setView(box)
            .setPositiveButton("Rename") { _, _ ->
                var newName = et.text.toString().trim()
                if (newName.isEmpty()) return@setPositiveButton
                if (!newName.lowercase().endsWith(".wav")) newName += ".wav"
                val target = File(f.parentFile, newName)
                if (target.exists() && target != f) {
                    Toast.makeText(this, "A file with that name exists", Toast.LENGTH_SHORT).show()
                } else if (f.renameTo(target)) {
                    lastLibSig = ""
                    refreshLibrary()
                } else {
                    Toast.makeText(this, "Rename failed", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteFile(f: File) {
        AlertDialog.Builder(this)
            .setTitle("Delete recording?")
            .setMessage(f.name)
            .setPositiveButton("Delete") { _, _ ->
                if (f.delete()) {
                    lastLibSig = ""
                    refreshLibrary()
                } else {
                    Toast.makeText(this, "Delete failed", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }
}
