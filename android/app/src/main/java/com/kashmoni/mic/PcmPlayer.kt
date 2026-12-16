package com.kashmoni.mic

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

/**
 * File player built on MediaCodec + AudioTrack instead of MediaPlayer.
 *
 * It exists because two phones have to play the same track at the same moment:
 * with our own AudioTrack we can pre-fill the buffer while paused and call
 * play() at an exact uptime, and we can read the real playhead
 * (AudioTrack.playbackHeadPosition) to see where the sound actually is.
 *
 * All decoding/playing happens on one worker thread. Commands (prepare, playAt,
 * pause, seekTo, release) are queued and handled in order. Callbacks fire on
 * the main thread.
 */
class PcmPlayer(private val ctx: Context) {

    private companion object {
        const val C_PREPARE = 1
        const val C_PLAY_AT = 2
        const val C_PAUSE = 3
        const val C_SEEK = 4
        const val C_RELEASE = 5

        fun now(): Long = SystemClock.elapsedRealtime()
    }

    var onReady: ((Int) -> Unit)? = null
    var onFinished: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val qLock = Object()
    private val cmds = ArrayList<LongArray>()

    @Volatile private var srcToOpen: String? = null
    @Volatile private var quitting = false
    @Volatile private var posMs = 0
    @Volatile private var durMs = 0
    @Volatile private var ready = false
    @Volatile private var playing = false

    private var wake: PowerManager.WakeLock? = null

    init {
        Thread({ workerLoop() }, "PcmPlayer").start()
    }

    fun isReady(): Boolean = ready
    fun isPlaying(): Boolean = playing
    fun positionMs(): Int = posMs
    fun durationMs(): Int = durMs

    /** Load [src] (a content:// uri or an absolute file path) and decode from its start. */
    fun prepare(src: String) {
        srcToOpen = src
        ready = false
        playing = false
        post(C_PREPARE, 0, 0)
    }

    /** Start (or resume) so the first sample leaves the speaker at local uptime [uptimeMs]. */
    fun playAt(uptimeMs: Long) {
        post(C_PLAY_AT, uptimeMs, 0)
    }

    fun pause() {
        post(C_PAUSE, 0, 0)
    }

    /**
     * Jump to [ms]. If [resumeAtUptime] >= 0 playback resumes at that uptime
     * (in the past = right now); otherwise the current paused/playing state is kept.
     */
    fun seekTo(ms: Int, resumeAtUptime: Long = -1L) {
        post(C_SEEK, ms.toLong(), resumeAtUptime)
    }

    fun release() {
        post(C_RELEASE, 0, 0)
        quitting = true
    }

    private fun post(c: Int, a: Long, b: Long) {
        synchronized(qLock) {
            cmds.add(longArrayOf(c.toLong(), a, b))
            qLock.notifyAll()
        }
    }

    private fun take(): LongArray? {
        synchronized(qLock) {
            if (cmds.isEmpty()) return null
            return cmds.removeAt(0)
        }
    }

    private fun acquireWake() {
        try {
            if (wake == null) {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wake = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kmic:play")
                wake?.setReferenceCounted(false)
            }
            if (wake?.isHeld != true) wake?.acquire()
        } catch (_: Throwable) {
        }
    }

    private fun releaseWake() {
        try {
            if (wake?.isHeld == true) wake?.release()
        } catch (_: Throwable) {
        }
    }

    private fun usbOut(): AudioDeviceInfo? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val mono = channels == 1
        val mask = if (mono) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val want = maxOf(minBuf, sampleRate * (if (mono) 1 else 2) * 2 / 2)   // ~0.5 s
        val tr = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(mask)
                        .build()
                )
                .setBufferSizeInBytes(want)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Throwable) {
            null
        } ?: return null
        val sink = usbOut()
        if (sink != null) {
            try {
                tr.setPreferredDevice(sink)
            } catch (_: Throwable) {
            }
        }
        return tr
    }

    @Suppress("LongMethod")
    private fun workerLoop() {
        var ex: MediaExtractor? = null
        var dec: MediaCodec? = null
        var track: AudioTrack? = null
        var sr = 0
        var ch = 2
        var baseFrame = 0L
        var framesWritten = 0L
        var dropBeforeUs = -1L
        var inputDone = false
        var eos = false
        var doneSent = false
        var readySent = false
        val chunks = ArrayDeque<ByteArray>()
        var chunkOff = 0
        var queuedBytes = 0
        var playAt = -1L
        var paused = true
        val info = MediaCodec.BufferInfo()

        fun closeAll() {
            chunks.clear()
            chunkOff = 0
            queuedBytes = 0
            try {
                track?.pause()
            } catch (_: Throwable) {
            }
            try {
                track?.flush()
            } catch (_: Throwable) {
            }
            try {
                track?.release()
            } catch (_: Throwable) {
            }
            track = null
            try {
                dec?.stop()
            } catch (_: Throwable) {
            }
            try {
                dec?.release()
            } catch (_: Throwable) {
            }
            dec = null
            try {
                ex?.release()
            } catch (_: Throwable) {
            }
            ex = null
            sr = 0
            ch = 2
            baseFrame = 0
            framesWritten = 0
            dropBeforeUs = -1
            inputDone = false
            eos = false
            doneSent = false
            readySent = false
            playAt = -1
            paused = true
            ready = false
            playing = false
            posMs = 0
            durMs = 0
            releaseWake()
        }

        fun seek(ms: Int) {
            val e = ex ?: return
            val d = dec ?: return
            val t = track
            val target = ms.coerceAtLeast(0)
            try {
                t?.pause()
            } catch (_: Throwable) {
            }
            try {
                t?.flush()
            } catch (_: Throwable) {
            }
            chunks.clear()
            chunkOff = 0
            queuedBytes = 0
            framesWritten = 0
            baseFrame = if (sr > 0) target.toLong() * sr / 1000L else 0L
            dropBeforeUs = target.toLong() * 1000L
            try {
                e.seekTo(target.toLong() * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            } catch (_: Throwable) {
            }
            try {
                d.flush()
            } catch (_: Throwable) {
            }
            inputDone = false
            eos = false
            doneSent = false
            playing = false
            posMs = target
        }

        while (!quitting) {
            var worked = false

            // ------------------------------------------------------ commands
            while (true) {
                val c = take() ?: break
                worked = true
                when (c[0].toInt()) {
                    C_PREPARE -> {
                        closeAll()
                        val src = srcToOpen
                        if (src != null) {
                            var err: String? = null
                            try {
                                val e = MediaExtractor()
                                if (src.startsWith("/")) e.setDataSource(src)
                                else e.setDataSource(ctx, Uri.parse(src), null)
                                var ti = -1
                                for (i in 0 until e.trackCount) {
                                    val f = e.getTrackFormat(i)
                                    val m = f.getString(MediaFormat.KEY_MIME) ?: ""
                                    if (m.startsWith("audio/")) {
                                        ti = i
                                        break
                                    }
                                }
                                if (ti < 0) throw IllegalStateException("no audio track in this file")
                                val fmt = e.getTrackFormat(ti)
                                val dur = if (fmt.containsKey(MediaFormat.KEY_DURATION))
                                    fmt.getLong(MediaFormat.KEY_DURATION) / 1000L else 0L
                                e.selectTrack(ti)
                                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                                val d = MediaCodec.createDecoderByType(mime)
                                d.configure(fmt, null, null, 0)
                                d.start()
                                ex = e
                                dec = d
                                durMs = dur.toInt()
                            } catch (t: Throwable) {
                                closeAll()
                                err = t.message ?: "cannot play this file"
                            }
                            if (err != null) {
                                val m = err
                                main.post { onError?.invoke(m) }
                            }
                        }
                    }
                    C_PLAY_AT -> {
                        paused = false
                        playAt = if (c[1] <= now()) -1L else c[1]
                    }
                    C_PAUSE -> {
                        paused = true
                        playAt = -1
                        try {
                            track?.pause()
                        } catch (_: Throwable) {
                        }
                        playing = false
                        releaseWake()
                    }
                    C_SEEK -> {
                        seek(c[1].toInt())
                        if (c[2] >= 0) {
                            paused = false
                            playAt = if (c[2] <= now()) -1L else c[2]
                        } else if (!paused) {
                            playAt = -1
                        }
                    }
                    C_RELEASE -> {
                        closeAll()
                        quitting = true
                    }
                }
            }

            val d = dec
            val e = ex
            if (d != null && e != null) {
                // ------------------------------------------ feed the decoder
                if (!inputDone) {
                    val iIdx = try {
                        d.dequeueInputBuffer(0)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (iIdx >= 0) {
                        val buf = d.getInputBuffer(iIdx)
                        if (buf != null) {
                            buf.clear()
                            val size = try {
                                e.readSampleData(buf, 0)
                            } catch (_: Throwable) {
                                -1
                            }
                            if (size < 0) {
                                d.queueInputBuffer(iIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                d.queueInputBuffer(iIdx, 0, size, e.sampleTime, 0)
                                e.advance()
                            }
                            worked = true
                        }
                    }
                }

                // ------------------------------------------ drain decoder output
                val limit = if (sr > 0) sr * ch * 2 / 2 else Int.MAX_VALUE   // ~0.5 s of PCM queued
                var guard = 0
                while (queuedBytes < limit && guard++ < 8) {
                    val oIdx = try {
                        d.dequeueOutputBuffer(info, 0)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (oIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = d.outputFormat
                        sr = try {
                            f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        } catch (_: Throwable) {
                            48000
                        }
                        ch = try {
                            f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        } catch (_: Throwable) {
                            2
                        }
                        if (ch < 1) ch = 2
                        track?.release()
                        track = buildTrack(sr, ch)
                        worked = true
                        if (!readySent) {
                            readySent = true
                            ready = true
                            val dur = durMs
                            main.post { onReady?.invoke(dur) }
                        }
                        continue
                    }
                    if (oIdx < 0) break
                    val out = d.getOutputBuffer(oIdx)
                    val eosFlag = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (out != null && info.size > 0 && sr > 0) {
                        var off = info.offset
                        var len = info.size
                        val fb = 2 * ch
                        if (dropBeforeUs >= 0) {
                            val endUs = info.presentationTimeUs +
                                (info.size.toLong() / fb) * 1000000L / sr
                            if (endUs <= dropBeforeUs) {
                                len = 0
                            } else if (info.presentationTimeUs < dropBeforeUs) {
                                val skipFrames = (dropBeforeUs - info.presentationTimeUs) * sr / 1000000L
                                val skip = (skipFrames * fb).toInt().coerceAtMost(len - (len % fb))
                                off += skip
                                len -= skip
                            }
                            if (info.presentationTimeUs + 2000L >= dropBeforeUs) dropBeforeUs = -1
                        }
                        if (len > 0) {
                            out.position(off)
                            out.limit(off + len)
                            val arr = ByteArray(len)
                            out.get(arr)
                            chunks.addLast(arr)
                            queuedBytes += len
                        }
                    }
                    d.releaseOutputBuffer(oIdx, false)
                    worked = true
                    if (eosFlag) {
                        eos = true
                        break
                    }
                }
            }

            val t = track
            if (t != null) {
                // ------------------------------------------ fill the AudioTrack
                while (chunks.isNotEmpty()) {
                    val c = chunks.first()
                    val w = try {
                        t.write(c, chunkOff, c.size - chunkOff, AudioTrack.WRITE_NON_BLOCKING)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (w <= 0) break
                    chunkOff += w
                    queuedBytes -= w
                    framesWritten += w / (2 * ch)
                    worked = true
                    if (chunkOff >= c.size) {
                        chunks.removeFirst()
                        chunkOff = 0
                    }
                }

                // ------------------------------------------ start / pause
                if (!paused) {
                    if (playAt < 0 || now() >= playAt) {
                        if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            try {
                                t.play()
                            } catch (_: Throwable) {
                            }
                            acquireWake()
                        }
                        playAt = -1
                        playing = true
                    }
                } else if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    try {
                        t.pause()
                    } catch (_: Throwable) {
                    }
                    playing = false
                    releaseWake()
                }

                // ------------------------------------------ playhead → position
                if (sr > 0) {
                    val head = try {
                        t.playbackHeadPosition.toLong()
                    } catch (_: Throwable) {
                        0L
                    }
                    posMs = ((baseFrame + head.coerceAtLeast(0L)) * 1000L / sr).toInt()
                }

                // ------------------------------------------ end of file
                if (eos && chunks.isEmpty() && !doneSent && playing) {
                    val head = try {
                        t.playbackHeadPosition.toLong()
                    } catch (_: Throwable) {
                        0L
                    }
                    if (head >= framesWritten) {
                        doneSent = true
                        playing = false
                        paused = true
                        releaseWake()
                        main.post { onFinished?.invoke() }
                    }
                }
            }

            if (!worked) {
                try {
                    Thread.sleep(if (dec == null) 25 else 3)
                } catch (_: InterruptedException) {
                }
            }
        }
        closeAll()
    }
}
