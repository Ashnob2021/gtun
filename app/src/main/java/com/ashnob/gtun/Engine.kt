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

/** Daily Apps Script quota: 20,000 UrlFetch calls per Google account,
 *  so the cap scales with the number of configured relays. */
object QuotaPolicy {
    const val CALLS_PER_RELAY = 20000
    fun dailyCap(relayCount: Int): Int = maxOf(1, relayCount) * CALLS_PER_RELAY
    fun percent(calls: Int, relayCount: Int): Int = calls * 100 / dailyCap(relayCount)

    /** Only enabled Google relays carry the 20,000/day Apps Script quota.
     *  A Vercel (or other) relay has its own separate limits, so it adds
     *  nothing to this cap; 0 means no Google quota applies at all. */
    fun googleDailyCap(enabledRelays: List<String>): Int =
        enabledRelays.count { SniOptions.isGoogleRelay(it) } * CALLS_PER_RELAY
    fun hasNonGoogle(enabledRelays: List<String>): Boolean =
        enabledRelays.any { !SniOptions.isGoogleRelay(it) }
    fun googlePercent(calls: Int, enabledRelays: List<String>): Int {
        val cap = googleDailyCap(enabledRelays)
        return if (cap == 0) 0 else calls * 100 / cap
    }
}

object GtState {
    @Volatile var status: GtStatus = GtStatus.READY
    @Volatile var message: String = ""
    @Volatile var latencyMs: Long = -1
    @Volatile var connections: Int = 0
    @Volatile var callsSession: Int = 0
    @Volatile var avgRtMs: Long = -1
    @Volatile var relayStatus: List<String> = emptyList()
    private val callTimes = ArrayDeque<Long>()
    @Synchronized fun recordCall() {
        val now = System.currentTimeMillis()
        callTimes.addLast(now)
        while (callTimes.isNotEmpty() && now - callTimes.first() > 60000) callTimes.removeFirst()
    }
    @Synchronized fun callsPerMin(): Int {
        val now = System.currentTimeMillis()
        while (callTimes.isNotEmpty() && now - callTimes.first() > 60000) callTimes.removeFirst()
        return callTimes.size
    }
    private val listeners = mutableSetOf<() -> Unit>()
    @Synchronized fun addListener(l: () -> Unit) { listeners.add(l) }
    @Synchronized fun removeListener(l: () -> Unit) { listeners.remove(l) }
    fun notifyChange() { synchronized(this) { listeners.toList() }.forEach { try { it() } catch (_: Exception) {} } }
}

/**
 * Call-rate policy. Evidence from phone (build-6): ~580 calls in a few
 * minutes of light use. Cause: "active" (data in last 12s) allowed
 * min(8, 1+connections) overlapping pollers with a 2s server wait; Telegram
 * keeps many connections and frequent small data, so 8 pollers cycled at
 * GAS round-trip speed (~3s) => ~160 calls/min. Concurrency must scale with
 * actual bytes in flight, not connection count: light traffic needs 1-2
 * calls in flight, bulk transfer earns the full pool of 8.
 */
object PollPolicy {
    const val BULK_PENDING = 131072
    const val BULK_DOWN_10S = 262144
    const val MED_PENDING = 32768
    const val MED_DOWN_10S = 65536

    fun isBulk(pending: Int, down10s: Int) = pending > BULK_PENDING || down10s > BULK_DOWN_10S
    fun isMedium(pending: Int, down10s: Int) = pending > MED_PENDING || down10s > MED_DOWN_10S

    /** Total relay calls allowed in flight. */
    fun maxInFlight(pending: Int, down10s: Int, active: Boolean): Int = when {
        isBulk(pending, down10s) -> 8
        isMedium(pending, down10s) -> 4
        active -> 2
        else -> 1
    }

    /** Poll-only (no upload ops) calls allowed in flight. */
    fun maxPollers(pending: Int, down10s: Int): Int = when {
        isBulk(pending, down10s) -> 4
        isMedium(pending, down10s) -> 2
        else -> 1
    }

    /** Server long-poll wait (ms) for a poll-only call. */
    fun pollWaitMs(pending: Int, down10s: Int, active: Boolean, idleStreak: Int): Int = when {
        isBulk(pending, down10s) -> 2000
        isMedium(pending, down10s) -> 3000
        active -> 5000
        else -> minOf(4000 * (1 shl minOf(idleStreak, 2)), 15000)
    }

    /** Pause after an empty reply, so pollers do not spin relay calls. */
    fun emptyPauseMs(pending: Int, down10s: Int): Long = when {
        isBulk(pending, down10s) -> 350L
        isMedium(pending, down10s) -> 500L
        else -> 1000L
    }
}


/**
 * Per-relay health for failover. Healthy relays are used round-robin. A
 * failed relay (HTTP error, quota error, timeout, invalid response) goes
 * into cooldown: 1 min, doubling per consecutive failure to max 15 min.
 * Calls go only to healthy relays. When a cooldown expires the relay is
 * half-open: exactly one probe call is allowed through; success restores
 * it (backoff reset), failure re-cools it with the doubled backoff. If
 * every relay is down, pick() returns -1 and workers wait instead of
 * hammering dead relays or dropping ops.
 */
class RelayPool(private val size: Int) {
    private val cooldownUntil = LongArray(size)
    private val backoffMs = LongArray(size) { INITIAL_BACKOFF_MS }
    private val failures = IntArray(size)
    private var rr = 0
    private var probing = -1

    @Synchronized fun pick(now: Long): Int {
        // Healthy (never failed, or recovered): round-robin.
        for (k in 0 until size) {
            val i = (rr + k) % size
            if (cooldownUntil[i] == 0L) { rr = (i + 1) % size; return i }
        }
        // Half-open: cooldown expired, allow a single probe.
        if (probing < 0) {
            for (k in 0 until size) {
                val i = (rr + k) % size
                if (cooldownUntil[i] in 1..now) {
                    probing = i; rr = (i + 1) % size; return i
                }
            }
        }
        return -1
    }

    /** Give back a picked relay without using it (e.g. poll slot denied). */
    @Synchronized fun release(i: Int) { if (probing == i) probing = -1 }

    @Synchronized fun onSuccess(i: Int) {
        cooldownUntil[i] = 0L
        backoffMs[i] = INITIAL_BACKOFF_MS
        failures[i] = 0
        if (probing == i) probing = -1
    }

    @Synchronized fun onFailure(i: Int, now: Long) {
        cooldownUntil[i] = now + backoffMs[i]
        backoffMs[i] = minOf(backoffMs[i] * 2, MAX_BACKOFF_MS)
        failures[i]++
        if (probing == i) probing = -1
    }

    @Synchronized fun healthyCount(now: Long): Int =
        (0 until size).count { cooldownUntil[it] == 0L || cooldownUntil[it] <= now }

    /** Ms until the soonest cooldown expires; 500 if a probe is in flight. */
    @Synchronized fun nextRetryInMs(now: Long): Long {
        if (probing >= 0) return 500L
        val soonest = (0 until size).minOfOrNull { cooldownUntil[it] } ?: return 500L
        return maxOf(200L, soonest - now)
    }

    @Synchronized fun cooldownRemainingMs(i: Int, now: Long): Long =
        maxOf(0L, cooldownUntil[i] - now)

    @Synchronized fun status(now: Long): List<String> = (0 until size).map { i ->
        when {
            cooldownUntil[i] == 0L -> "Relay ${i + 1}: healthy"
            probing == i -> "Relay ${i + 1}: probing"
            cooldownUntil[i] <= now -> "Relay ${i + 1}: half-open"
            else -> "Relay ${i + 1}: cooldown ${(cooldownUntil[i] - now + 999) / 1000}s"
        }
    }

    companion object {
        const val INITIAL_BACKOFF_MS = 60_000L
        const val MAX_BACKOFF_MS = 900_000L
    }
}

/**
 * gtun client engine: local SOCKS5 (127.0.0.1:1080) whose TCP connections are
 * batched as JSON ops to the relay (Google Apps Script -> Cloudflare Worker ->
 * Durable Object holding real sockets). Kotlin port of gtun_client.py:
 * K=8 overlapping relay calls, per-connection sequence numbers both ways,
 * adaptive polling, round-robin across healthy relays with failover.
 */
class Engine(
    private val relays: List<String>,
    private val key: String,
    private val sni: String = SniOptions.DEFAULT,
    private val onCalls: (Int) -> Unit,
) {
    private val session = "app" + (System.currentTimeMillis() % 100000000)
    private val running = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private val conns = ConcurrentHashMap<Int, Conn>()
    private val nextId = AtomicInteger(1)
    private val pool = RelayPool(relays.size)
    private val retryOps = ArrayDeque<JSONObject>()
    private val retryLock = Object()
    private val inFlight = AtomicInteger(0)
    private val pollInFlight = AtomicInteger(0)
    private val slotLock = Object()
    private val downEvents = ArrayDeque<Pair<Long, Int>>()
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
        publishRelayStatus()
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
        GtState.relayStatus = emptyList()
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
                lastDataAt = System.currentTimeMillis()
                synchronized(lock) { lock.notifyAll() }
            }
            cn.closed = true
            synchronized(lock) { lock.notifyAll() }
        } catch (_: Exception) {
            try { c.close() } catch (_: Exception) {}
        }
    }

    // ---------- relay batching ----------
    private fun publishRelayStatus() {
        GtState.relayStatus = pool.status(System.currentTimeMillis())
        GtState.notifyChange()
    }

    private fun takeOps(): JSONArray {
        val ops = JSONArray()
        synchronized(retryLock) {
            while (retryOps.isNotEmpty()) ops.put(retryOps.removeFirst())
        }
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
                    synchronized(downEvents) { downEvents.addLast(System.currentTimeMillis() to data.size) }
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

    private fun downBytes10s(): Int {
        val cutoff = System.currentTimeMillis() - 10000
        synchronized(downEvents) {
            while (downEvents.isNotEmpty() && downEvents.first().first < cutoff) downEvents.removeFirst()
            return downEvents.sumOf { it.second }
        }
    }

    private fun batchWorker(idx: Int) {
        while (running.get()) {
            if (conns.isEmpty()) { synchronized(lock) { lock.wait(500) }; continue }
            val pending = pendingBytes()
            val down10s = downBytes10s()
            val active = System.currentTimeMillis() - lastDataAt < 8000
            // Reserve a slot atomically BEFORE claiming ops, so workers never
            // hold upload bytes hostage while waiting, and never overshoot
            // the cap by all checking inFlight at the same moment.
            val maxInFlight = PollPolicy.maxInFlight(pending, down10s, active)
            val reserved = synchronized(slotLock) {
                if (inFlight.get() >= maxInFlight) false
                else { inFlight.incrementAndGet(); true }
            }
            if (!reserved) { synchronized(lock) { lock.wait(150) }; continue }
            val relayIdx = pool.pick(System.currentTimeMillis())
            if (relayIdx < 0) {
                // All relays in cooldown (or a half-open probe is in
                // flight): wait without claiming ops, so nothing is lost.
                inFlight.decrementAndGet()
                publishRelayStatus()
                Thread.sleep(minOf(pool.nextRetryInMs(System.currentTimeMillis()), 2000L))
                continue
            }
            var ops = takeOps()
            val isPoll = ops.length() == 0
            if (isPoll) {
                val pollReserved = synchronized(slotLock) {
                    if (pollInFlight.get() >= PollPolicy.maxPollers(pending, down10s)) false
                    else { pollInFlight.incrementAndGet(); true }
                }
                if (!pollReserved) {
                    pool.release(relayIdx)
                    inFlight.decrementAndGet()
                    synchronized(lock) { lock.wait(200) }; continue
                }
            }
            if (!isPoll) {
                idleStreak.set(0)
                var up = 0; var hasOpen = false
                for (i in 0 until ops.length()) {
                    up += ops.getJSONObject(i).optString("d", "").length
                    if (ops.getJSONObject(i).optBoolean("open", false)) hasOpen = true
                }
                // Coalesce small writes: 300ms is noise next to a ~3s GAS
                // round trip but merges Telegram's small bursts into one
                // call. Open-only ops wait briefly for the ClientHello that
                // almost always follows. Bulk uploads go immediately.
                val coalesceMs = when {
                    up == 0 && hasOpen -> 150L
                    up in 1 until 16384 -> 300L
                    else -> 0L
                }
                if (coalesceMs > 0) {
                    Thread.sleep(coalesceMs)
                    val more = takeOps()
                    for (i in 0 until more.length()) ops.put(more.getJSONObject(i))
                }
            }
            var up = 0
            for (i in 0 until ops.length()) up += ops.getJSONObject(i).optString("d", "").length
            val wait = when {
                ops.length() > 0 -> when {
                    up > PollPolicy.BULK_PENDING -> 800
                    up > PollPolicy.MED_PENDING -> 2000
                    else -> 4000
                }
                else -> PollPolicy.pollWaitMs(pending, down10s, active, idleStreak.getAndIncrement())
            }
            val relay = relays[relayIdx]
            try {
                val got = deliver(relayPost(relay, ops, wait))
                pool.onSuccess(relayIdx)
                publishRelayStatus()
                if (!got) Thread.sleep(PollPolicy.emptyPauseMs(pendingBytes(), downBytes10s()))
            } catch (e: Exception) {
                // Failover: cool this relay down and requeue the ops with
                // their original seq numbers. The Worker buffers ops by
                // seq per connection, so a requeued op still applies in
                // order ahead of newer buffered ops. (If the request had
                // actually reached the Worker and only the response was
                // lost, the op may apply twice; that is the loss-vs-
                // duplicate tradeoff until the Worker dedups by seq.)
                pool.onFailure(relayIdx, System.currentTimeMillis())
                if (ops.length() > 0) synchronized(retryLock) {
                    for (i in ops.length() - 1 downTo 0) retryOps.addFirst(ops.getJSONObject(i))
                }
                publishRelayStatus()
                synchronized(lock) { lock.notifyAll() }
                Thread.sleep(if (pool.healthyCount(System.currentTimeMillis()) > 0) 200 else 1000)
            } finally {
                inFlight.decrementAndGet()
                if (isPoll) pollInFlight.decrementAndGet()
            }
        }
    }

    private fun relayPost(relay: String, ops: JSONArray, wait: Int): JSONObject {
        // Protocol v2: the whole request is AES-256-GCM encrypted with the
        // user key (SHA-256 of it); the key itself is never sent, so the
        // Apps Script relay only forwards ciphertext.
        val plain = JSONObject()
            .put("s", session).put("wait", wait).put("ops", ops)
            .toString()
        val body = GtCrypto.envelope(key, GtCrypto.AAD_REQ, plain)
            .toByteArray(Charsets.UTF_8)
        val t0 = System.currentTimeMillis()
        val (code, text) = if (SniOptions.useFronting(sni, relay)) {
            frontedExchange(relay, body)
        } else {
            directExchange(relay, body)
        }
        onCalls(1)
        GtState.callsSession += 1
        GtState.recordCall()
        val rt = System.currentTimeMillis() - t0
        rtSum.addAndGet(rt); val n = rtCount.incrementAndGet()
        GtState.avgRtMs = rtSum.get() / n
        if (code == 401) throw Exception("Unauthorized: wrong key (worker rejected the encrypted request)")
        if (code !in 200..299) throw Exception("HTTP $code")
        val plainText = try {
            GtCrypto.openEnvelope(key, GtCrypto.AAD_RESP, text)
        } catch (e: Exception) {
            throw Exception("Bad encrypted response (wrong key?)")
        }
        val json = JSONObject(plainText)
        if (json.has("e")) throw Exception(json.optString("e"))
        return json
    }

    /** Direct mode: plain HTTPS to script.google.com (its own SNI). */
    private fun directExchange(relay: String, body: ByteArray): Pair<Int, String> {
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
            return code to text
        }
        throw Exception("Too many redirects")
    }

    /**
     * Fronted mode: every hop (relay POST and the googleusercontent
     * redirect GET) goes over raw TLS with the chosen Google SNI and the
     * real host in the HTTP Host header, so neither script.google.com
     * nor script.googleusercontent.com appears as SNI. Verified from
     * server 13: fronted redirect GET returns 200.
     */
    private fun frontedExchange(relay: String, body: ByteArray): Pair<Int, String> {
        var url = URL(relay)
        var method = "POST"
        var payload: ByteArray? = body
        repeat(6) {
            val resp = FrontedHttp.request(sni, url, method, payload, UA)
            if (resp.code in intArrayOf(301, 302, 303, 307, 308)) {
                val loc = resp.header("Location")
                    ?: throw Exception("HTTP ${resp.code} without Location")
                url = URL(url, loc)
                if (resp.code != 307 && resp.code != 308) { method = "GET"; payload = null }
                return@repeat
            }
            return resp.code to resp.body.toString(Charsets.UTF_8)
        }
        throw Exception("Too many redirects")
    }

    companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    }
}
