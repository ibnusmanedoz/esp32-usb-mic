package com.kashmoni.mic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Records the (USB) microphone at 48 kHz / 16-bit mono into a WAV file in the
 * app's external Music folder. Runs as a foreground service so recording
 * continues with the screen off. UI reads the public volatile fields.
 */
class RecorderService : Service() {

    companion object {
        const val SAMPLE_RATE = 48000
        const val ACTION_START = "com.kashmoni.mic.START"
        const val ACTION_PAUSE = "com.kashmoni.mic.PAUSE"
        const val ACTION_RESUME = "com.kashmoni.mic.RESUME"
        const val ACTION_STOP = "com.kashmoni.mic.STOP"
        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 42

        /** 0 idle, 1 recording, 2 paused */
        @Volatile var state = 0
        @Volatile var elapsedMs = 0L
        @Volatile var peakDb = -120f
        @Volatile var rmsDb = -120f
        @Volatile var routed = ""
        @Volatile var lastFile: File? = null

        fun recDir(c: android.content.Context): File {
            val base = c.getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC) ?: File(c.filesDir, "Music")
            if (!base.exists()) base.mkdirs()
            return base
        }
    }

    @Volatile private var stopRequested = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (state == 0) startRecording()
            ACTION_PAUSE -> if (state == 1) state = 2
            ACTION_RESUME -> if (state == 2) state = 1
            ACTION_STOP -> stopRequested = true
        }
        return START_NOT_STICKY
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText("48 kHz / 16-bit mono WAV")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun startRecording() {
        ensureChannel()
        startForeground(NOTIF_ID, buildNotification())

        val name = "mic-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".wav"
        val file = File(recDir(this), name)

        stopRequested = false
        state = 1
        elapsedMs = 0L
        peakDb = -120f
        rmsDb = -120f
        routed = ""
        lastFile = null

        worker = Thread({ recordLoop(file) }, "recorder").also { it.start() }
    }

    private fun recordLoop(file: File) {
        var rec: AudioRecord? = null
        var writer: WavWriter? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = maxOf(minBuf * 2, 9600)
            rec = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                routed = "microphone unavailable"
                return
            }
            writer = WavWriter(file, SAMPLE_RATE, 1)
            val buf = ShortArray(960)
            rec.startRecording()
            var totalFrames = 0L
            var lastRouteCheck = 0L

            while (!stopRequested) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) {
                    Thread.sleep(5)
                    continue
                }
                if (state == 1) {
                    writer.write(buf, n)
                    totalFrames += n
                    elapsedMs = totalFrames * 1000L / SAMPLE_RATE
                    var peak = 0
                    var sumSq = 0.0
                    for (i in 0 until n) {
                        val v = buf[i].toInt()
                        val a = abs(v)
                        if (a > peak) peak = a
                        sumSq += v.toDouble() * v
                    }
                    peakDb = toDb(peak.toFloat())
                    rmsDb = toDb(sqrt(sumSq / n).toFloat())
                } else {
                    peakDb = -120f
                    rmsDb = -120f
                }
                val now = System.currentTimeMillis()
                if (now - lastRouteCheck >= 1000) {
                    lastRouteCheck = now
                    val rd = rec.routedDevice
                    routed = rd?.productName?.toString() ?: "(system default mic)"
                }
            }
            try {
                rec.stop()
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        } finally {
            try {
                writer?.close()
            } catch (_: Exception) {
            }
            try {
                rec?.release()
            } catch (_: Exception) {
            }
            if (file.exists() && file.length() > 44) lastFile = file
            peakDb = -120f
            rmsDb = -120f
            state = 0
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun toDb(v: Float): Float {
        if (v <= 0f) return -120f
        return 20f * log10(v / 32768f)
    }

    override fun onDestroy() {
        stopRequested = true
        super.onDestroy()
    }
}
