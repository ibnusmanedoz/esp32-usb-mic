package com.kashmoni.mic

import android.os.SystemClock
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import kotlin.random.Random

/**
 * Wi-Fi pairing between two phones running this app.
 *
 * One phone hosts (it owns the transport controls), the other joins.
 * Each phone plays its OWN local file through [PcmPlayer]; nothing but small
 * JSON lines go over the wire ("sync": the playhead is at pos at this host
 * clock time) so the guest can line up its own AudioTrack and stay in step.
 * The legacy "load" path (host pushing the file bytes) is still parsed but
 * no longer used. The guest measures the clock difference with ping/pong (NTP style).
 *
 * Wire format: one JSON object per line, UTF-8, '\n' terminated. A "load"
 * line is followed by exactly `size` raw bytes of the file.
 */
object SyncConst {
    const val TCP_PORT = 47892
    const val UDP_PORT = 47893
    const val BEACON_TAG = "KMIC"
}

/** Line + raw-bytes reader/writer on a socket. */
class LineIO(sock: Socket) {
    private val ins = BufferedInputStream(sock.getInputStream(), 1 shl 16)
    private val out = BufferedOutputStream(sock.getOutputStream(), 1 shl 16)

    fun sendJson(o: JSONObject) {
        out.write(o.toString().toByteArray(Charsets.UTF_8))
        out.write('\n'.code)
        out.flush()
    }

    fun sendBytes(data: ByteArray) {
        out.write(data)
        out.flush()
    }

    fun readLine(): String? {
        val sb = StringBuilder()
        while (true) {
            val b = ins.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString()
            if (b != '\r'.code) sb.append(b.toChar())
        }
    }

    fun readFile(f: File, size: Long): Boolean {
        val buf = ByteArray(1 shl 16)
        var left = size
        f.parentFile?.mkdirs()
        f.outputStream().use { o ->
            while (left > 0) {
                val n = ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) return false
                o.write(buf, 0, n)
                left -= n
            }
        }
        return true
    }
}

/** Returns a fresh 4-digit pairing code. */
internal fun newPairCode(): String = String.format(Locale.US, "%04d", Random.nextInt(10000))

/** Local IPv4 addresses of this phone, for showing in the UI. */
fun localIpv4(): String {
    try {
        for (ni in NetworkInterface.getNetworkInterfaces()) {
            if (!ni.isUp || ni.isLoopback) continue
            for (ia in ni.interfaceAddresses) {
                val a = ia.address
                if (a is Inet4Address && !a.isLoopbackAddress) return a.hostAddress ?: ""
            }
        }
    } catch (_: Throwable) {
    }
    return ""
}

private fun broadcastAddrs(): List<InetAddress> {
    val out = ArrayList<InetAddress>()
    try {
        out.add(InetAddress.getByName("255.255.255.255"))
        for (ni in NetworkInterface.getNetworkInterfaces()) {
            if (!ni.isUp || ni.isLoopback) continue
            for (ia in ni.interfaceAddresses) {
                val b = ia.broadcast
                if (b != null) out.add(b)
            }
        }
    } catch (_: Throwable) {
    }
    return out
}

/** A host phone seen on the local network. */
data class FoundHost(val name: String, val ip: String, val port: Int)

/**
 * Guest side discovery: listen for a few seconds to the host beacons
 * ("KMIC|<name>|<port>") and return the hosts heard. Blocking - call off the
 * main thread.
 */
fun discoverHosts(timeoutMs: Int = 3000): List<FoundHost> {
    val out = LinkedHashMap<String, FoundHost>()
    var ds: DatagramSocket? = null
    try {
        ds = DatagramSocket(null)
        ds.reuseAddress = true
        ds.broadcast = true
        ds.bind(InetSocketAddress(SyncConst.UDP_PORT))
        ds.soTimeout = 400
        val buf = ByteArray(256)
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val p = DatagramPacket(buf, buf.size)
            try {
                ds.receive(p)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Throwable) {
                break
            }
            val s = String(p.data, 0, p.length, Charsets.UTF_8)
            val parts = s.split('|')
            if (parts.size >= 3 && parts[0] == SyncConst.BEACON_TAG) {
                val ip = p.address?.hostAddress ?: continue
                val port = parts[2].toIntOrNull() ?: SyncConst.TCP_PORT
                out[ip] = FoundHost(parts[1].ifBlank { "Host" }, ip, port)
            }
        }
    } catch (_: Throwable) {
    } finally {
        try {
            ds?.close()
        } catch (_: Throwable) {
        }
    }
    return out.values.toList()
}

/** Host side: listens for one guest, sends file + sync lines. */
class SyncHost(private val name: String, private val listener: Listener) {

    interface Listener {
        fun onStatus(text: String)
        fun onGuestJoined(guest: String)
        fun onGuestLeft()
        fun onGuestReady(durMs: Int)
        fun onGuestError(why: String)
    }

    val code: String = newPairCode()

    private var server: ServerSocket? = null
    private var sock: Socket? = null
    private var io: LineIO? = null
    private val wlock = Any()

    @Volatile private var running = false
    @Volatile var guestName: String? = null
        private set

    val hasGuest: Boolean
        get() = sock != null && guestName != null

    fun start() {
        running = true
        try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(SyncConst.TCP_PORT))
            server = s
        } catch (t: Throwable) {
            listener.onStatus("Cannot open port ${SyncConst.TCP_PORT}: ${t.message}")
            running = false
            return
        }
        Thread({ acceptLoop() }, "kmic-host").start()
        Thread({ beaconLoop() }, "kmic-beacon").start()
    }

    fun stop() {
        running = false
        val s = sock
        if (s != null) {
            send(JSONObject().put("t", "bye"))
        }
        try {
            sock?.close()
        } catch (_: Throwable) {
        }
        try {
            server?.close()
        } catch (_: Throwable) {
        }
        sock = null
        io = null
        guestName = null
        server = null
    }

    private fun acceptLoop() {
        val srv = server ?: return
        while (running) {
            val s = try {
                srv.accept()
            } catch (_: Throwable) {
                break
            }
            try {
                s.tcpNoDelay = true
                try {
                    s.keepAlive = true
                } catch (_: Throwable) {
                }
                val l = LineIO(s)
                val line = l.readLine()
                if (line == null) {
                    s.close()
                    continue
                }
                val j = JSONObject(line)
                val busy = guestName != null
                val okCode = j.optString("code") == code
                if (j.optString("t") != "join" || busy || !okCode) {
                    l.sendJson(
                        JSONObject().put("t", "err")
                            .put("why", if (busy) "the host is already paired" else "wrong code")
                    )
                    s.close()
                    continue
                }
                val gname = j.optString("name", "Guest").take(40).ifBlank { "Guest" }
                sock = s
                io = l
                guestName = gname
                l.sendJson(JSONObject().put("t", "ok").put("name", name))
                listener.onGuestJoined(gname)
                readLoop(l)
            } catch (_: Throwable) {
            }
            val was = guestName
            sock = null
            io = null
            guestName = null
            try {
                s.close()
            } catch (_: Throwable) {
            }
            if (was != null) listener.onGuestLeft()
        }
    }

    private fun readLoop(l: LineIO) {
        while (running) {
            val line = try {
                l.readLine()
            } catch (_: Throwable) {
                null
            } ?: return
            val tRecv = System.currentTimeMillis()
            val m = try {
                JSONObject(line)
            } catch (_: Throwable) {
                continue
            }
            when (m.optString("t")) {
                "ping" -> {
                    val tSend = System.currentTimeMillis()
                    send(
                        JSONObject().put("t", "pong")
                            .put("t0", m.optLong("t0"))
                            .put("t1", tRecv)
                            .put("t2", tSend)
                    )
                }
                "loaded" -> listener.onGuestReady(m.optInt("dur", 0))
                "err" -> listener.onGuestError(m.optString("why", "unknown"))
                "bye" -> return
            }
        }
    }

    private fun beaconLoop() {
        var ds: DatagramSocket? = null
        try {
            ds = DatagramSocket()
            ds.broadcast = true
            val msg = "${SyncConst.BEACON_TAG}|${name.take(24)}|${SyncConst.TCP_PORT}".toByteArray()
            while (running) {
                for (a in broadcastAddrs()) {
                    try {
                        ds.send(DatagramPacket(msg, msg.size, a, SyncConst.UDP_PORT))
                    } catch (_: Throwable) {
                    }
                }
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        } catch (_: Throwable) {
        } finally {
            try {
                ds?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun send(o: JSONObject) {
        synchronized(wlock) {
            try {
                io?.sendJson(o)
            } catch (_: Throwable) {
            }
        }
    }

    /** Send the file for a track; the guest answers with "loaded". */
    fun sendLoad(name: String, bytes: ByteArray) {
        synchronized(wlock) {
            val l = io ?: return
            try {
                l.sendJson(JSONObject().put("t", "load").put("name", name).put("size", bytes.size))
                l.sendBytes(bytes)
            } catch (_: Throwable) {
            }
        }
    }

    /** "the playhead is at [pos] ms at host wall-clock time [atHostMs]". */
    fun sendSync(pos: Int, atHostMs: Long) {
        send(JSONObject().put("t", "sync").put("pos", pos).put("at", atHostMs))
    }

    fun sendSeek(pos: Int, atHostMs: Long) {
        send(JSONObject().put("t", "seek").put("pos", pos).put("at", atHostMs))
    }

    fun sendPause(pos: Int) {
        send(JSONObject().put("t", "pause").put("pos", pos))
    }

    fun sendStop() {
        send(JSONObject().put("t", "stop"))
    }
}

/** Guest side: finds a host, connects, follows its playback. */
class SyncGuest(private val name: String, private val cacheDir: File, private val listener: Listener) {

    interface Listener {
        fun onStatus(text: String)
        fun onDisconnected(why: String)
        fun onLoad(file: File, name: String)
        fun onSync(posMs: Int, localUptimeMs: Long)
        fun onSeek(posMs: Int, localUptimeMs: Long)
        fun onPause(posMs: Int)
        fun onStop()
    }

    private var sock: Socket? = null
    private var io: LineIO? = null
    private val wlock = Any()

    @Volatile private var running = false
    @Volatile private var offsetMs = 0L          // host clock  =  local clock + offsetMs
    @Volatile private var bestRtt = Long.MAX_VALUE

    /** Host wall-clock time → this phone's elapsedRealtime(). */
    fun toLocalUptime(hostWallMs: Long): Long {
        val wallNow = System.currentTimeMillis()
        val upNow = SystemClock.elapsedRealtime()
        return upNow + (hostWallMs - offsetMs - wallNow)
    }

    fun connect(host: String, port: Int, code: String) {
        Thread(fun() {
            try {
                val s = Socket()
                s.connect(InetSocketAddress(host, port), 5000)
                s.tcpNoDelay = true
                try {
                    s.keepAlive = true
                } catch (_: Throwable) {
                }
                val l = LineIO(s)
                l.sendJson(JSONObject().put("t", "join").put("code", code).put("name", name.take(24)))
                val line = l.readLine()
                if (line == null) {
                    listener.onDisconnected("the host closed the connection")
                    s.close()
                    return
                }
                val j = JSONObject(line)
                if (j.optString("t") != "ok") {
                    s.close()
                    listener.onDisconnected(j.optString("why", "refused"))
                    return
                }
                sock = s
                io = l
                // Fresh clock sync for every connection (a reconnect may be
                // many minutes later, and a stale offset would be worse than
                // none).
                bestRtt = Long.MAX_VALUE
                offsetMs = 0L
                running = true
                listener.onStatus("Connected to ${j.optString("name", host)} — following its playback")
                Thread({ pingLoop() }, "kmic-guest-ping").start()
                readLoop(l)
            } catch (t: Throwable) {
                listener.onDisconnected(t.message ?: "connection failed")
            }
        }, "kmic-guest").start()
    }

    fun disconnect() {
        if (running) {
            send(JSONObject().put("t", "bye"))
        }
        running = false
        try {
            sock?.close()
        } catch (_: Throwable) {
        }
        sock = null
        io = null
    }

    fun sendLoaded(durMs: Int) {
        send(JSONObject().put("t", "loaded").put("dur", durMs))
    }

    fun sendError(why: String) {
        send(JSONObject().put("t", "err").put("why", why))
    }

    private fun send(o: JSONObject) {
        synchronized(wlock) {
            try {
                io?.sendJson(o)
            } catch (_: Throwable) {
            }
        }
    }

    private fun pingLoop() {
        while (running) {
            val t0 = System.currentTimeMillis()
            synchronized(wlock) {
                try {
                    io?.sendJson(JSONObject().put("t", "ping").put("t0", t0))
                } catch (_: Throwable) {
                }
            }
            try {
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun readLoop(l: LineIO) {
        var why = "host closed the connection"
        try {
            while (running) {
                val line = l.readLine() ?: break
                val m = JSONObject(line)
                when (m.optString("t")) {
                    "pong" -> {
                        val t3 = System.currentTimeMillis()
                        val t0 = m.optLong("t0")
                        val t1 = m.optLong("t1")
                        val t2 = m.optLong("t2")
                        val rtt = (t3 - t0) - (t2 - t1)
                        // bestRtt starts at Long.MAX_VALUE: adding 2 to it
                        // overflows, so the very first pong would never be
                        // accepted and the clock offset would stay 0.
                        if (rtt >= 0 && (bestRtt == Long.MAX_VALUE || rtt <= bestRtt + 2)) {
                            val off = ((t1 - t0) + (t2 - t3)) / 2
                            // Only trust small round trips: a big one has an
                            // uneven path and would give a bad clock offset.
                            if (bestRtt == Long.MAX_VALUE || rtt <= bestRtt) bestRtt = rtt
                            offsetMs = off
                        }
                    }
                    "load" -> {
                        val fname = m.optString("name", "track.bin")
                        val size = m.optLong("size", 0)
                        val safe = fname.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(60).ifBlank { "track" }
                        listener.onStatus("Receiving $safe (${size / 1024} KB)…")
                        val out = File(cacheDir, safe)
                        if (!l.readFile(out, size)) {
                            listener.onDisconnected("file transfer broke")
                            break
                        }
                        listener.onLoad(out, fname)
                    }
                    "sync" -> listener.onSync(m.optInt("pos", 0), toLocalUptime(m.optLong("at")))
                    "seek" -> listener.onSeek(m.optInt("pos", 0), toLocalUptime(m.optLong("at")))
                    "pause" -> listener.onPause(m.optInt("pos", 0))
                    "stop" -> listener.onStop()
                    "bye" -> {
                        why = "the host ended the session"
                        break
                    }
                }
            }
        } catch (t: Throwable) {
            why = t.message ?: "connection lost"
        }
        running = false
        try {
            sock?.close()
        } catch (_: Throwable) {
        }
        sock = null
        io = null
        listener.onDisconnected(why)
    }

}
