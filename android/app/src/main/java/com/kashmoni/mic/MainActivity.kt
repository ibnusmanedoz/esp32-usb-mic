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
import android.os.SystemClock
import android.os.Build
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
        private const val ROLE_SOLO = "solo"
        private const val ROLE_HOST = "host"
        private const val ROLE_GUEST = "guest"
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

    // ---- pair two phones (host / guest) ----
    private var role = ROLE_SOLO
    private var syncHost: SyncHost? = null
    private var syncGuest: SyncGuest? = null
    private var pairCode = ""
    private var pcm: PcmPlayer? = null
    private var hostTrackName = ""
    /** Host: the file sent to the guest phone (speaker B). */
    private var guestTrackName = ""
    private var guestTrackSrc = ""
    private var guestReady = false
    private var pushToken = ""
    private lateinit var tvHostTracks: TextView
    private var pausedPos = 0
    private var lastSyncSent = 0L
    private val syncExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    private lateinit var tvPairInfo: TextView
    private lateinit var tvHostCode: TextView
    private lateinit var tvGuestStatus: TextView
    private lateinit var llHost: LinearLayout
    private lateinit var llGuest: LinearLayout
    private lateinit var etHost: EditText
    private lateinit var etCode: EditText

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
            tickPairSync()
            tickCount++
            if (tickCount % 10 == 0) refreshLibrary()
            handler.postDelayed(this, 150)
        }
    }

    /**
     * Lightweight ticker that keeps running while the app is paused (screen
     * off / another app in front): it only keeps the host's playhead synced to
     * the guest, without touching views. The full [ticker] is resumed in
     * onResume().
     */
    private val bgTicker = object : Runnable {
        override fun run() {
            tickPairSync()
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
                } else {
                    val q = pcm
                    if (q != null && role == ROLE_HOST && seekBar != null) {
                        val up = SystemClock.elapsedRealtime() + 300
                        q.seekTo(seekBar.progress, up)
                        val h = syncHost
                        if (h != null) {
                            val at = upToWall(up)
                            syncExec.execute { h.sendSeek(seekBar.progress, at) }
                        }
                    }
                }
            }
        })

        initPairUi()
    }

    override fun onResume() {
        super.onResume()
        val f = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        registerReceiver(usbReceiver, f)
        handler.removeCallbacks(bgTicker)
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        // Keep the host→guest playhead sync alive in the background.
        handler.removeCallbacks(bgTicker)
        handler.postDelayed(bgTicker, 150)
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
        super.onPause()
    }

    override fun onDestroy() {
        try {
            SessionService.stop(this)
        } catch (_: Exception) {
        }
        try {
            syncHost?.stop()
        } catch (_: Exception) {
        }
        try {
            syncGuest?.disconnect()
        } catch (_: Exception) {
        }
        try {
            pcm?.release()
        } catch (_: Exception) {
        }
        pcm = null
        try {
            syncExec.shutdownNow()
        } catch (_: Exception) {
        }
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
            tv.setOnClickListener {
                if (role == ROLE_HOST) askHostTarget(item.first, item.second, i) else playIndex(i)
            }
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
        if (role == ROLE_GUEST) {
            Toast.makeText(this, "The host chooses what plays here", Toast.LENGTH_SHORT).show()
            return
        }
        if (role == ROLE_HOST) {
            askHostTarget(queue[i].first, queue[i].second, i)
            return
        }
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
        if (role != ROLE_SOLO) {
            togglePlayPauseNet()
            return
        }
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
        if (role != ROLE_SOLO) {
            val p = pcm
            if (p != null && p.isReady()) {
                try {
                    p.pause()
                } catch (_: Throwable) {
                }
                p.seekTo(0)
            }
            pausedPos = 0
            if (role == ROLE_HOST) {
                val h = syncHost
                if (h != null && h.hasGuest) syncExec.execute { h.sendStop() }
            }
            btnPlayPause.text = "Play"
            btnPlayPause.isEnabled = p != null && p.isReady()
            btnPlayStop.isEnabled = p != null
            tvNow.text = if (role == ROLE_HOST) "Stopped — press Play" else "Nothing playing"
            tvRoute.text = ""
            sbPlay.progress = 0
            tvTime.text = "0:00 / 0:00"
            refreshFiles()
            return
        }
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
        val p = player
        if (p == null) {
            val q = pcm ?: return
            if (!q.isReady()) return
            val dur = q.durationMs()
            val pos = q.positionMs()
            if (dur > 0) {
                sbPlay.max = dur
                if (!seeking) sbPlay.progress = pos
                tvTime.text = fmt(pos.toLong()) + " / " + fmt(dur.toLong())
            }
            return
        }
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
        if (role == ROLE_GUEST) {
            Toast.makeText(this, "The host chooses what plays here", Toast.LENGTH_SHORT).show()
            return
        }
        if (role == ROLE_HOST) {
            askHostTarget(f.name, f.absolutePath, -1)
            return
        }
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

    // ------------------------------------------------------ pair two phones

    private fun deviceName(): String {
        val m = try {
            Build.MODEL
        } catch (_: Throwable) {
            null
        }
        return (m ?: "Phone").ifBlank { "Phone" }.take(24)
    }

    private fun upNow(): Long = SystemClock.elapsedRealtime()

    private fun upToWall(up: Long): Long =
        System.currentTimeMillis() + (up - SystemClock.elapsedRealtime())

    private fun ui(f: () -> Unit) {
        handler.post { if (!isFinishing && !isDestroyed) f() }
    }

    private fun initPairUi() {
        tvPairInfo = findViewById(R.id.tvPairInfo)
        tvHostCode = findViewById(R.id.tvHostCode)
        tvHostTracks = findViewById(R.id.tvHostTracks)
        tvGuestStatus = findViewById(R.id.tvGuestStatus)
        llHost = findViewById(R.id.llHost)
        llGuest = findViewById(R.id.llGuest)
        etHost = findViewById(R.id.etHost)
        etCode = findViewById(R.id.etCode)
        etHost.setText(prefs.getString("hostIp", "") ?: "")
        etCode.setText(prefs.getString("hostCode", "") ?: "")
        findViewById<Button>(R.id.btnRoleHost).setOnClickListener { setRole(ROLE_HOST) }
        findViewById<Button>(R.id.btnRoleGuest).setOnClickListener { setRole(ROLE_GUEST) }
        findViewById<Button>(R.id.btnRoleOff).setOnClickListener { setRole(ROLE_SOLO) }
        findViewById<Button>(R.id.btnHostRestart).setOnClickListener {
            if (role == ROLE_HOST) setRole(ROLE_HOST)
        }
        findViewById<Button>(R.id.btnFindHost).setOnClickListener { findHosts() }
        findViewById<Button>(R.id.btnGuestConnect).setOnClickListener { connectGuest() }
        findViewById<Button>(R.id.btnGuestDisconnect).setOnClickListener {
            stopPairing()
            setRole(ROLE_GUEST)
            tvGuestStatus.text = "Not paired."
        }
        setRole(prefs.getString("role", ROLE_SOLO) ?: ROLE_SOLO)
    }

    private fun setRole(r: String) {
        stopPairing()
        releasePcm()
        releasePlayer()
        curIndex = -1
        btnPlayPause.text = "Play"
        btnPlayPause.isEnabled = false
        btnPlayStop.isEnabled = false
        tvNow.text = "Nothing playing"
        tvRoute.text = ""
        sbPlay.progress = 0
        tvTime.text = "0:00 / 0:00"
        role = r
        prefs.edit().putString("role", r).apply()
        llHost.visibility = if (r == ROLE_HOST) View.VISIBLE else View.GONE
        llGuest.visibility = if (r == ROLE_GUEST) View.VISIBLE else View.GONE
        when (r) {
            ROLE_HOST -> startHost()
            ROLE_GUEST -> {
                tvPairInfo.text = "Guest — find the host or type its IP and the 4-digit code, then tap Pair."
                tvGuestStatus.text = "Not paired."
            }
            else -> tvPairInfo.text = "Solo — this phone plays on its own."
        }
        if (r == ROLE_SOLO) {
            SessionService.stop(this)
        } else {
            SessionService.start(this, if (r == ROLE_HOST) "Hosting — waiting for guest" else "Guest — not paired")
        }
        refreshFiles()
    }

    private fun stopPairing() {
        val h = syncHost
        syncHost = null
        if (h != null) {
            try {
                syncExec.execute { h.stop() }
            } catch (_: Exception) {
                h.stop()
            }
        }
        val g = syncGuest
        syncGuest = null
        if (g != null) {
            try {
                syncExec.execute { g.disconnect() }
            } catch (_: Exception) {
                g.disconnect()
            }
        }
        pairCode = ""
    }

    private fun startHost() {
        val name = deviceName()
        val h = SyncHost(name, object : SyncHost.Listener {
            override fun onStatus(text: String) {
                ui { tvHostCode.text = "Host: $name · code $pairCode\n$text" }
            }

            override fun onGuestJoined(guest: String) {
                ui {
                    tvPairInfo.text = "Paired with $guest — this phone controls playback."
                    tvHostCode.text = "Host: $name · code $pairCode\nGuest: $guest connected"
                    SessionService.start(this@MainActivity, "Host · paired with $guest")
                    val p = pcm
                    if (p != null && p.isReady() && !p.isPlaying()) {
                        pausedPos = p.positionMs()
                    }
                    // New guest connection: (re)send the speaker-B file if one is chosen.
                    if (guestTrackName.isNotEmpty()) {
                        guestReady = false
                        pushGuestTrack()
                    }
                    refreshHostTracks()
                }
            }

            override fun onGuestLeft() {
                ui {
                    tvPairInfo.text = "Guest left — waiting for a guest (code $pairCode)."
                    tvHostCode.text = "Host: $name · code $pairCode\nListening on port ${SyncConst.TCP_PORT}"
                    SessionService.start(this@MainActivity, "Host · waiting for guest")
                    guestReady = false
                    refreshHostTracks()
                }
            }

            override fun onGuestReady(durMs: Int) {
                ui {
                    guestReady = true
                    refreshHostTracks()
                    val p = pcm
                    val h = syncHost
                    if (p != null && p.isReady() && p.isPlaying() && h != null) {
                        // guest became ready mid-play: pull it to the host's playhead
                        val pos = p.positionMs()
                        val w = System.currentTimeMillis() + 300
                        syncExec.execute { h.sendSeek(pos, w) }
                        tvNow.text = "Playing on both: $hostTrackName  +  $guestTrackName"
                    } else {
                        tvNow.text = "Ready — press Play: ${hostTrackName.ifEmpty { "—" }}  +  ${guestTrackName.ifEmpty { "—" }}"
                    }
                }
            }

            override fun onGuestError(why: String) {
                ui { tvHostCode.text = "Host: $name · code $pairCode\nGuest error: $why" }
            }
        })
        pairCode = h.code
        syncHost = h
        h.start()
        SessionService.start(this, "Host · waiting for guest (code $pairCode)")
        tvPairInfo.text = "Host — waiting for a guest to pair (code $pairCode)."
        tvHostCode.text = "Host: $name · code $pairCode\nListening on port ${SyncConst.TCP_PORT}"
    }

    private fun findHosts() {
        val btn = findViewById<Button>(R.id.btnFindHost)
        btn.isEnabled = false
        tvGuestStatus.text = "Searching the Wi-Fi for hosts…"
        Thread({
            val list = try {
                discoverHosts(3500)
            } catch (_: Throwable) {
                emptyList()
            }
            ui {
                btn.isEnabled = true
                if (list.isEmpty()) {
                    tvGuestStatus.text = "No host found. Make sure both phones are on the same Wi-Fi, the host tapped Host, then type the host's IP."
                } else if (list.size == 1) {
                    val f0 = list[0]
                    etHost.setText(f0.ip)
                    tvGuestStatus.text = "Found \"${f0.name}\" at ${f0.ip} — type the code and tap Pair."
                } else {
                    tvGuestStatus.text = "Found ${list.size} hosts — pick one."
                    AlertDialog.Builder(this)
                        .setTitle("Pick the host")
                        .setItems(list.map { "${it.name} (${it.ip})" }.toTypedArray()) { _, which ->
                            etHost.setText(list[which].ip)
                            tvGuestStatus.text = "Selected ${list[which].name} at ${list[which].ip} — type the code and tap Pair."
                        }
                        .show()
                }
            }
        }, "kmic-find").start()
    }

    private fun connectGuest() {
        val ip = etHost.text.toString().trim()
        val code = etCode.text.toString().trim()
        if (ip.isEmpty()) {
            Toast.makeText(this, "Enter the host's IP (or tap Find host)", Toast.LENGTH_SHORT).show()
            return
        }
        if (code.length != 4) {
            Toast.makeText(this, "Enter the 4-digit code shown on the host", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit().putString("hostIp", ip).putString("hostCode", code).apply()
        val old = syncGuest
        syncGuest = null
        if (old != null) {
            try {
                syncExec.execute { old.disconnect() }
            } catch (_: Exception) {
                old.disconnect()
            }
        }
        releasePcm()
        val g = SyncGuest(deviceName(), cacheDir, object : SyncGuest.Listener {
            override fun onStatus(text: String) {
                SessionService.start(this@MainActivity, "Guest · " + text.take(90))
                ui { tvGuestStatus.text = text }
            }

            override fun onDisconnected(why: String) {
                SessionService.start(this@MainActivity, "Guest · disconnected: " + why.take(70))
                ui {
                    releasePcm()
                    btnPlayPause.text = "Play"
                    btnPlayPause.isEnabled = false
                    btnPlayStop.isEnabled = false
                    tvGuestStatus.text = "Disconnected: $why"
                    tvPairInfo.text = "Guest — not paired."
                    tvNow.text = "Nothing playing"
                    tvRoute.text = ""
                    sbPlay.progress = 0
                    tvTime.text = "0:00 / 0:00"
                }
            }

            override fun onLoad(file: File, name: String) {
                handler.post {
                    if (role != ROLE_GUEST) return@post
                    hostTrackName = name
                    tvNow.text = "Paired · loading: $name"
                    val p = newPcm()
                    p.onReady = { dur ->
                        if (role == ROLE_GUEST) {
                            tvNow.text = "Paired with host · $name"
                            btnPlayStop.isEnabled = true
                            btnPlayPause.isEnabled = false
                            btnPlayPause.text = "Play"
                            val g2 = syncGuest
                            if (g2 != null) syncExec.execute { g2.sendLoaded(dur) }
                        }
                    }
                    p.onFinished = { }
                    p.onError = { e ->
                        val g2 = syncGuest
                        if (g2 != null) syncExec.execute { g2.sendError(e) }
                        tvNow.text = "Guest cannot play this file: $e"
                    }
                    p.prepare(file.absolutePath)
                }
            }

            override fun onSync(posMs: Int, localUptimeMs: Long) {
                handler.post { guestSync(posMs, localUptimeMs) }
            }

            override fun onSeek(posMs: Int, localUptimeMs: Long) {
                handler.post { guestSeek(posMs, localUptimeMs) }
            }

            override fun onPause(posMs: Int) {
                handler.post {
                    val p = pcm ?: return@post
                    try {
                        p.pause()
                    } catch (_: Throwable) {
                    }
                    tvNow.text = "Paused by host · $hostTrackName"
                }
            }

            override fun onStop() {
                handler.post {
                    val p = pcm
                    try {
                        p?.pause()
                    } catch (_: Throwable) {
                    }
                    p?.seekTo(0)
                    tvNow.text = if (p != null && p.isReady()) "Stopped · $hostTrackName" else "Nothing playing"
                    tvRoute.text = ""
                    sbPlay.progress = 0
                    tvTime.text = "0:00 / 0:00"
                }
            }
        })
        syncGuest = g
        tvGuestStatus.text = "Connecting to $ip…"
        g.connect(ip, SyncConst.TCP_PORT, code)
    }

    private fun guestSync(posMs: Int, localWallAt: Long) {
        val p = pcm ?: return
        if (role != ROLE_GUEST || !p.isReady()) return
        val dur = p.durationMs()
        // localWallAt is on THIS phone's elapsedRealtime() clock (SyncGuest
        // converts the host's wall clock with the ping offset), so compare it
        // with upNow(), not with System.currentTimeMillis().
        val behind = (upNow() - localWallAt).coerceAtLeast(0)
        val target = (posMs + behind).coerceAtLeast(0).toInt()
        if (dur > 0 && target >= dur) return
        if (!p.isPlaying()) {
            // host is playing but we are not: jump in and start
            p.seekTo(target, upNow() + 120)
            tvNow.text = "Following host · $hostTrackName"
        } else {
            val diff = p.positionMs() - target
            if (diff > 180 || diff < -180) p.seekTo(target, upNow() + 40)
        }
    }

    private fun guestSeek(posMs: Int, localWallAt: Long) {
        val p = pcm ?: return
        if (role != ROLE_GUEST || !p.isReady()) return
        val delay = (localWallAt - upNow()).coerceAtLeast(0)
        val target = (posMs + delay).coerceAtLeast(0).toInt()
        if (p.isPlaying() || delay > 0) {
            p.seekTo(target, upNow() + delay)
            tvNow.text = "Following host · $hostTrackName"
        } else {
            p.seekTo(target)
        }
    }

    private fun newPcm(): PcmPlayer {
        try {
            pcm?.release()
        } catch (_: Throwable) {
        }
        val p = PcmPlayer(this)
        pcm = p
        return p
    }

    private fun releasePcm() {
        try {
            pcm?.release()
        } catch (_: Throwable) {
        }
        pcm = null
    }

    /** Host: load a file (content uri or path) into PcmPlayer and share it with the guest. */
    private fun startNetSource(name: String, src: String, idx: Int) {
        if (role != ROLE_HOST) return
        releasePcm()
        curIndex = idx
        hostTrackName = name
        pausedPos = 0
        tvNow.text = "Loading: $name"
        btnPlayPause.text = "Play"
        btnPlayPause.isEnabled = false
        btnPlayStop.isEnabled = true
        refreshFiles()
        refreshHostTracks()
        handler.post {
            if (role != ROLE_HOST || hostTrackName != name) return@post
            val p = newPcm()
            p.onReady = { _ ->
                if (role == ROLE_HOST && hostTrackName == name) {
                    btnPlayPause.isEnabled = true
                    tvNow.text = "Speaker A ready: $name — press Play"
                }
            }
            p.onFinished = {
                if (role == ROLE_HOST && hostTrackName == name) {
                    stopPlayback()
                }
            }
            p.onError = { e ->
                if (role == ROLE_HOST && hostTrackName == name) {
                    tvNow.text = "Cannot play: $name ($e)"
                    btnPlayPause.isEnabled = false
                }
            }
            p.prepare(src)
        }
    }

    /** Host: pick which speaker a file goes to — A = this phone, B = the guest phone. */
    private fun askHostTarget(name: String, src: String, idx: Int = -1) {
        if (role != ROLE_HOST) return
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(arrayOf("Speaker A — this phone", "Speaker B — guest phone")) { _, which ->
                if (which == 0) startNetSource(name, src, idx) else setGuestSource(name, src, idx)
            }
            .show()
    }

    /** Host: choose a file for the guest phone (speaker B) and send it over the link. */
    private fun setGuestSource(name: String, src: String, idx: Int) {
        if (role != ROLE_HOST) return
        guestTrackName = name
        guestTrackSrc = src
        guestReady = false
        curIndex = idx
        refreshFiles()
        refreshHostTracks()
        tvNow.text = "Speaker B → guest: $name"
        pushGuestTrack()
    }

    /** Host: push the guest file bytes to the connected guest (ignored if nobody is paired yet). */
    private fun pushGuestTrack() {
        val h = syncHost ?: return
        val name = guestTrackName
        val src = guestTrackSrc
        if (name.isEmpty() || src.isEmpty()) return
        if (!h.hasGuest) {
            refreshHostTracks()
            return
        }
        val token = name + "|" + System.nanoTime()
        pushToken = token
        refreshHostTracks()
        syncExec.execute {
            val bytes = try {
                if (src.startsWith("/")) File(src).readBytes()
                else contentResolver.openInputStream(Uri.parse(src))?.use { it.readBytes() }
            } catch (_: Throwable) {
                null
            }
            if (bytes == null) {
                ui { if (pushToken == token) tvNow.text = "Cannot read: $name" }
                return@execute
            }
            ui { if (pushToken == token && guestTrackName == name) tvNow.text = "Sending to guest: $name" }
            val sent = try {
                syncHost?.sendLoad(name, bytes)
                true
            } catch (_: Throwable) {
                false
            }
            ui {
                if (pushToken == token && guestTrackName == name) {
                    tvNow.text = if (sent) "Sent to guest: $name — press Play" else "Guest send failed: $name"
                }
            }
        }
    }

    private fun refreshHostTracks() {
        if (role != ROLE_HOST) return
        val a = hostTrackName.ifEmpty { "—" }
        val b = guestTrackName.ifEmpty { "—" }
        val st = when {
            guestTrackName.isEmpty() -> ""
            guestReady -> " (ready)"
            syncHost?.hasGuest == true -> " (sending…)"
            else -> " (waiting for guest)"
        }
        tvHostTracks.text = "Speaker A (this phone): $a\nSpeaker B (guest phone): $b$st"
    }

    private fun startHostPlayback() {
        val p = pcm
        if (role != ROLE_HOST) return
        val localReady = p != null && p.isReady()
        val h = syncHost
        val guestOn = h != null && h.hasGuest && guestReady && guestTrackName.isNotEmpty()
        if (!localReady && !guestOn) return
        val pos = if (localReady) p!!.positionMs() else 0
        val startUp = upNow() + 350
        if (localReady) p!!.playAt(startUp)
        if (guestOn) {
            val atWall = upToWall(startUp)
            syncExec.execute { h?.sendSeek(pos, atWall) }
        }
        btnPlayPause.text = "Pause"
        btnPlayPause.isEnabled = true
        btnPlayStop.isEnabled = true
        val on = listOfNotNull(hostTrackName.takeIf { localReady }, guestTrackName.takeIf { guestOn })
            .joinToString("  +  ")
        tvNow.text = (if (guestOn) "Playing on both: " else "Playing: ") + on
        refreshHostTracks()
        val sink = usbSink()
        tvRoute.text = if (sink != null) "Output → ${sink.productName} (board) → mic"
        else "No USB audio output — playing on the phone speaker instead"
    }

    private fun togglePlayPauseNet() {
        if (role == ROLE_GUEST) {
            Toast.makeText(this, "You are the guest — the host controls playback", Toast.LENGTH_SHORT).show()
            return
        }
        if (role != ROLE_HOST) return
        val p = pcm ?: return
        if (!p.isReady()) return
        val h = syncHost
        if (p.isPlaying()) {
            pausedPos = p.positionMs()
            p.pause()
            btnPlayPause.text = "Play"
            tvNow.text = "Paused: " + hostTrackName
            if (h != null && h.hasGuest) {
                val pp = pausedPos
                syncExec.execute { h.sendPause(pp) }
            }
        } else {
            startHostPlayback()
        }
    }

    /** Called from the ticker: keep the guest's playhead aligned. */
    private fun tickPairSync() {
        if (role != ROLE_HOST) return
        val p = pcm ?: return
        val h = syncHost ?: return
        if (!p.isPlaying() || !h.hasGuest) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSyncSent < 350) return
        lastSyncSent = now
        val pos = p.positionMs()
        val w = System.currentTimeMillis()
        syncExec.execute { h.sendSync(pos, w) }
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }
}
