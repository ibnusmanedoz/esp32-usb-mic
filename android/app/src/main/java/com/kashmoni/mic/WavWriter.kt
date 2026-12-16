package com.kashmoni.mic

import java.io.RandomAccessFile

/** Writes a PCM 16-bit WAV file, patching the RIFF/data sizes on close(). */
class WavWriter(private val file: java.io.File, private val sampleRate: Int, private val channels: Int) {

    private val raf = RandomAccessFile(file, "rw")
    private val dataStart = 44L
    private var dataBytes = 0L

    init {
        raf.setLength(0)
        raf.write(ByteArray(44))
    }

    fun write(samples: ShortArray, count: Int) {
        val bytes = ByteArray(count * 2)
        var j = 0
        for (i in 0 until count) {
            val v = samples[i].toInt()
            bytes[j++] = (v and 0xFF).toByte()
            bytes[j++] = ((v shr 8) and 0xFF).toByte()
        }
        raf.write(bytes)
        dataBytes += bytes.size
    }

    fun close() {
        try {
            raf.seek(0)
            raf.write(header())
        } finally {
            raf.close()
        }
    }

    private fun header(): ByteArray {
        val h = ByteArray(44)
        fun putStr(off: Int, s: String) {
            for (i in s.indices) h[off + i] = s[i].code.toByte()
        }
        fun put32(off: Int, v: Long) {
            h[off] = (v and 0xFF).toByte()
            h[off + 1] = ((v shr 8) and 0xFF).toByte()
            h[off + 2] = ((v shr 16) and 0xFF).toByte()
            h[off + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun put16(off: Int, v: Int) {
            h[off] = (v and 0xFF).toByte()
            h[off + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val blockAlign = channels * 2
        putStr(0, "RIFF")
        put32(4, 36 + dataBytes)
        putStr(8, "WAVE")
        putStr(12, "fmt ")
        put32(16, 16)
        put16(20, 1)                       // PCM
        put16(22, channels)
        put32(24, sampleRate.toLong())
        put32(28, sampleRate.toLong() * blockAlign)
        put16(32, blockAlign)
        put16(34, 16)
        putStr(36, "data")
        put32(40, dataBytes)
        return h
    }
}
