package com.ashnob.gtun

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class GtStatus { READY, CONNECTING, CONNECTED, ERROR }

object GtState {
    @Volatile var status: GtStatus = GtStatus.READY
    @Volatile var message: String = ""
    @Volatile var latencyMs: Long = -1
    @Volatile var connections: Int = 0
    @Volatile var callsSession: Int = 0
    @Volatile var avgRtMs: Long = -1
    private val listeners = mutableSetOf<() -> Unit>()
    @Synchronized fun addListener(l: () -> Unit) { listeners.add(l) }
    @Synchronized fun removeListener(l: () -> Unit) { listeners.remove(l) }
    fun notifyChange() { synchronized(this) { listeners.toList() }.forEach { try { it() } catch (_: Exception) {} } }
}

/**
 * gtun client engine: local SOCKS5 (127.0.0.1:1080) whose TCP connections are
 * batched as JSON ops to the relay (Google Apps Script -> Cloudflare Worker ->
 * Durable Object holding real sockets). Kotlin port of gtun_client.py:
 * K=8 overlapping relay calls, per-connection sequence numbers both ways,
 * adaptive polling, round-robin across relays.
 */
class Engine(
    private val relays: List<String>,
    private val key: String,
    private val onCalls: (Int) -> Unit,
) {
    private val session = "app" + (System.currentTimeMillis() % 100000000)
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private val conns = ConcurrentHashMap<Int, Conn>()
    private val nextId = AtomicInteger(1)
    private val relayCounter = AtomicInteger(0)
    private val inFlight = AtomicInteger(0)
    @Volatile private var lastDataAt = 0L
    private val idleStreak = AtomicInteger(0)
    private val lock = Object()
    private val rtSum = AtomicLong(0)
    private val rtCount = AtomicInteger(0)

    private class Conn(val id: Int, val sock: Socket) {
        val pending = ByteArrayOutputStream()
        var openHost: String? = null
        var openPort: Int = 0
        @Volatile var closed = false
        var closeSent = false
        var upSeq = 0
        var downNext = 0
        val downBuf = HashMap<Int, JSONObject>()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val srv = ServerSocket(1080, 128, InetAddress.getByName("127.0.0.1"))
        server = srv
        repeat(8) { idx -> Thread({ batchWorker(idx) }, "gtun-batch-$idx").apply { isDaemon = true }.start() }
        Thread({
            while (running.get()) {
                try {
                    val c = srv.accept()
                    Thread({ handle(c) }, "gtun-conn").apply { isDaemon = true }.start()
                } catch (_: Exception) { if (!running.get()) break }
            }
        }, "gtun-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        running.set(false)
        try { server?.close() } catch (_: Exception) {}
        conns.values.forEach { try { it.sock.close() } catch (_: Exception) {} }
        conns.clear()
        GtState.connections = 0
    }

    // ---------- SOCKS5 (CONNECT only) ----------
    private fun readFully(input: InputStream, n: Int): ByteArray? {
        val buf = ByteArray(n); var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) return null
            off += r
        }
        return buf
    }

    private fun handle(c: Socket) {
        try {
            val input = c.getInputStream(); val out = c.getOutputStream()
            val ver = readFully(input, 1) ?: return c.close()
            if (ver[0].toInt() != 5) return c.close()
            val nm = readFully(input, 1) ?: return c.close()
            readFully(input, nm[0].toInt() and 0xFF) ?: return c.close()
            out.write(byteArrayOf(5, 0)); out.flush()
            val hdr = readFully(input, 4) ?: return c.close()
            if (hdr[1].toInt() != 1) { out.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0)); return c.close() }
            val host: String = when (hdr[3].toInt()) {
                1 -> InetAddress.getByAddress(readFully(input, 4) ?: return c.close()).hostAddress!!
                3 -> {
                    val ln = readFully(input, 1) ?: return c.close()
                    String(readFully(input, ln[0].toInt() and 0xFF) ?: return c.close(), Charsets.UTF_8)
                }
                4 -> InetAddress.getByAddress(readFully(input, 16) ?: return c.close()).hostAddress!!
                else -> { out.write(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0)); return c.close() }
            }
            val pb = readFully(input, 2) ?: return c.close()
            val port = ((pb[0].toInt() and 0xFF) shl 8) or (pb[1].toInt() and 0xFF)
            out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); out.flush()

            val cn = Conn(nextId.getAndIncrement(), c)
            cn.openHost = host; cn.openPort = port
            conns[cn.id] = cn
            GtState.connections = conns.size; GtState.notifyChange()
            synchronized(lock) { lock.notifyAll() }
            val buf = ByteArray(262144)
            while (running.get()) {
                val r = try { input.read(buf) } catch (_: Exception) { -1 }
                if (r < 0) break
                synchronized(cn.pending) { cn.pending.write(buf, 0, r) }
                synchronized(lock) { lock.notifyAll() }
            }
            cn.closed = true
            synchronized(lock) { lock.notifyAll() }
        } catch (_: Exception) {
            try { c.close() } catch (_: Exception) {}
        }
    }

    // ---------- relay batching ----------
    private fun takeOps(): JSONArray {
        val ops = JSONArray()
        for (cn in conns.values) {
            val op = JSONObject()
            op.put("c", cn.id)
            cn.openHost?.let { op.put("open", true); op.put("host", it); op.put("port", cn.openPort); cn.openHost = null }
            synchronized(cn.pending) {
                if (cn.pending.size() > 0) {
                    val all = cn.pending.toByteArray()
                    val chunk = all.copyOfRange(0, minOf(all.size, 131072))
                    cn.pending.reset()
                    if (all.size > chunk.size) cn.pending.write(all, chunk.size, all.size - chunk.size)
                    op.put("d", Base64.encodeToString(chunk, Base64.NO_WRAP))
                }
            }
            if (cn.closed && !cn.closeSent && cn.pending.size() == 0) { op.put("close", true); cn.closeSent = true }
            if (op.length() > 1) { op.put("seq", cn.upSeq++); ops.put(op) }
        }
        return ops
    }

    private fun pendingBytes(): Int = conns.values.sumOf { synchronized(it.pending) { it.pending.size() } }

    private fun deliver(out: JSONObject): Boolean {
        var got = false
        val arr = out.optJSONArray("r") ?: return false
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            val cn = conns[r.getInt("c")] ?: continue
            val entries = mutableListOf<JSONObject>()
            if (!r.has("seq")) entries.add(r) else {
                synchronized(cn.downBuf) {
                    cn.downBuf[r.getInt("seq")] = r
                    while (cn.downBuf.containsKey(cn.downNext)) entries.add(cn.downBuf.remove(cn.downNext++)!!)
                }
            }
            for (e in entries) {
                val d = e.optString("d", "")
                if (d.isNotEmpty()) {
                    val data = Base64.decode(d, Base64.NO_WRAP)
                    got = true
                    try { cn.sock.getOutputStream().write(data); cn.sock.getOutputStream().flush() } catch (_: Exception) {}
                }
                if (e.optBoolean("closed", false)) {
                    try { cn.sock.close() } catch (_: Exception) {}
                    conns.remove(e.getInt("c"))
                }
            }
        }
        if (got) { lastDataAt = System.currentTimeMillis(); idleStreak.set(0) }
        GtState.connections = conns.size
        GtState.notifyChange()
        return got
    }

    private fun batchWorker(idx: Int) {
        while (running.get()) {
            var ops = takeOps()
            val now = System.currentTimeMillis()
            val active = now - lastDataAt < 12000
            if (ops.length() == 0) {
                if (conns.isEmpty()) { synchronized(lock) { lock.wait(500) }; continue }
                if (!active && inFlight.get() >= 1) { synchronized(lock) { lock.wait(300) }; continue }
                if (active && inFlight.get() >= minOf(8, 1 + conns.size)) { Thread.sleep(100); continue }
                if (pendingBytes() > 0 && idx > 0) { Thread.sleep(50); continue }
            } else {
                var n = 0
                for (i in 0 until ops.length()) n += ops.getJSONObject(i).optString("d", "").length
                if (n in 1 until 8192 && inFlight.get() == 0) {
                    Thread.sleep(120)
                    val more = takeOps()
                    for (i in 0 until more.length()) ops.put(more.getJSONObject(i))
                }
            }
            var up = 0
            for (i in 0 until ops.length()) up += ops.getJSONObject(i).optString("d", "").length
            val wait = when {
                ops.length() > 0 -> if (up < 16384) 2500 else 800
                active -> 2000
                else -> minOf(4000 * (1 shl minOf(idleStreak.incrementAndGet(), 2)), 15000)
            }
            val relay = relays[(relayCounter.getAndIncrement() and Int.MAX_VALUE) % relays.size]
            inFlight.incrementAndGet()
            try {
                val got = deliver(relayPost(relay, ops, wait))
                if (!got && ops.length() == 0) Thread.sleep(350L + 120L * idx)
            } catch (e: Exception) {
                if (GtState.status == GtStatus.CONNECTING) {
                    GtState.status = GtStatus.ERROR
                    GtState.message = e.message ?: "Relay error"
                    GtState.notifyChange()
                }
                Thread.sleep(1000)
            } finally { inFlight.decrementAndGet() }
        }
    }

    private fun relayPost(relay: String, ops: JSONArray, wait: Int): JSONObject {
        val body = JSONObject()
            .put("k", key).put("s", session).put("wait", wait).put("ops", ops)
            .toString().toByteArray(Charsets.UTF_8)
        val t0 = System.currentTimeMillis()
        var url = relay
        var method = "POST"
        var payload: ByteArray? = body
        repeat(6) {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15000
            conn.readTimeout = 45000
            conn.setRequestProperty("User-Agent", UA)
            if (method == "POST") {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(payload!!) }
            } else conn.requestMethod = "GET"
            val code = conn.responseCode
            if (code in intArrayOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location") ?: throw Exception("HTTP $code without Location")
                url = URL(URL(url), loc).toString()
                // Apps Script answers POST with a 302 to googleusercontent;
                // the result is fetched with GET, like Python urllib does.
                if (code != 307 && code != 308) { method = "GET"; payload = null }
                conn.disconnect()
                return@repeat
            }
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.readBytes()?.toString(Charsets.UTF_8) ?: ""
            conn.disconnect()
            onCalls(1)
            GtState.callsSession += 1
            val rt = System.currentTimeMillis() - t0
            rtSum.addAndGet(rt); val n = rtCount.incrementAndGet()
            GtState.avgRtMs = rtSum.get() / n
            if (code !in 200..299) throw Exception("HTTP $code")
            val json = JSONObject(text)
            if (json.has("e")) throw Exception(json.optString("e"))
            return json
        }
        throw Exception("Too many redirects")
    }

    companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    }
}
