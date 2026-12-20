package com.ashnob.gtun

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

class GtService : Service() {
    private var engine: Engine? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEngine()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val store = Store(this)
        val relays = store.relays
        val key = store.key
        if (relays.isEmpty() || key.isEmpty()) {
            GtState.status = GtStatus.ERROR
            GtState.message = "Add a relay URL and key first"
            GtState.notifyChange()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIF_ID, notification("Connecting..."))
        } catch (e: Exception) {
            GtState.status = GtStatus.ERROR
            GtState.message = "Foreground service failed: ${e.javaClass.simpleName}: ${e.message}"
            GtState.notifyChange()
            stopSelf()
            return START_NOT_STICKY
        }
        GtState.status = GtStatus.CONNECTING
        GtState.message = ""
        GtState.latencyMs = -1
        GtState.callsSession = 0
        GtState.notifyChange()
        try {
            val eng = Engine(relays, key) { n -> store.addCalls(n) }
            engine = eng
            eng.start()
        } catch (e: Exception) {
            GtState.status = GtStatus.ERROR
            GtState.message = e.message ?: "Could not start proxy"
            GtState.notifyChange()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        Thread({ connectionTest() }, "gtun-test").apply { isDaemon = true }.start()
        return START_STICKY
    }

    /** Real test: fetch a page through our own SOCKS5 -> relay -> Worker. */
    private fun connectionTest() {
        val t0 = System.currentTimeMillis()
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", 1080), 5000)
                s.soTimeout = 60000
                val out = s.getOutputStream(); val input = s.getInputStream()
                out.write(byteArrayOf(5, 1, 0)); out.flush()
                readN(input, 2)
                val host = "example.com".toByteArray(Charsets.UTF_8)
                out.write(byteArrayOf(5, 1, 0, 3, host.size.toByte()))
                out.write(host)
                out.write(byteArrayOf(0, 80)); out.flush()
                val head = readN(input, 10)
                if (head[1].toInt() != 0) throw Exception("SOCKS connect failed")
                out.write("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val resp = ByteArray(4096)
                var total = 0
                while (total < resp.size) {
                    val r = input.read(resp, total, resp.size - total)
                    if (r < 0) break
                    total += r
                    if (String(resp, 0, total, Charsets.UTF_8).contains("200")) break
                }
                val text = String(resp, 0, total, Charsets.UTF_8)
                if (!text.contains("200")) throw Exception("Test page did not return 200")
            }
            GtState.latencyMs = System.currentTimeMillis() - t0
            GtState.status = GtStatus.CONNECTED
            GtState.message = ""
            updateNotification("Connected · 127.0.0.1:1080")
        } catch (e: Exception) {
            if (GtState.status == GtStatus.CONNECTING) {
                GtState.status = GtStatus.ERROR
                GtState.message = "Connection test failed: ${e.message}"
                updateNotification("Connection test failed")
            }
        }
        GtState.notifyChange()
    }

    private fun readN(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n); var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw Exception("Unexpected end of stream")
            off += r
        }
        return buf
    }

    private fun stopEngine() {
        engine?.stop(); engine = null
        GtState.status = GtStatus.READY
        GtState.message = ""
        GtState.latencyMs = -1
        GtState.notifyChange()
    }

    override fun onDestroy() { stopEngine(); super.onDestroy() }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "gtun", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("gtun")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
    }

    companion object {
        const val ACTION_STOP = "com.ashnob.gtun.STOP"
        private const val CHANNEL = "gtun"
        private const val NOTIF_ID = 1

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, GtService::class.java))
        }
        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, GtService::class.java).setAction(ACTION_STOP))
        }
    }
}
