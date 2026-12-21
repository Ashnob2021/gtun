package com.ashnob.gtun

import android.os.Build
import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Domain-fronted relay transport: TLS to a Google edge IP with the chosen
 * Google SNI (e.g. www.google.com), HTTP Host set to the real relay host
 * (script.google.com, and script.googleusercontent.com on the redirect
 * hop). DPI sees only the chosen SNI. Certificate chain is validated by
 * the default trust manager and the certificate must be valid for the
 * chosen SNI hostname; verification is never disabled.
 */
object FrontedHttp {

    /** One HTTP request (no redirect following) over fronted TLS. */
    fun request(
        sni: String,
        url: URL,
        method: String,
        payload: ByteArray?,
        userAgent: String,
    ): HttpResponse {
        val ips = resolveEdgeIps(sni)
        var lastError: Exception? = null
        for (ip in ips) {
            try {
                return requestVia(ip, sni, url, method, payload, userAgent)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw Exception(
            "SNI fronting via $sni failed on ${ips.size} edge IP(s): " +
                "${lastError?.javaClass?.simpleName}: ${lastError?.message}"
        )
    }

    private fun resolveEdgeIps(sni: String): List<InetAddress> {
        val all = try {
            InetAddress.getAllByName(sni).toList()
        } catch (e: Exception) {
            throw Exception("Cannot resolve SNI host $sni: ${e.message}")
        }
        // Poisoned DNS on filtered networks answers with private/reserved
        // addresses; never connect to those.
        val usable = all.filter { isPublic(it) }
        if (usable.isEmpty()) {
            throw Exception(
                "DNS for $sni returned only private/reserved addresses " +
                    "(${all.joinToString { it.hostAddress ?: "?" }}); " +
                    "pick another SNI or use direct mode"
            )
        }
        // IPv4 first: most reliable on the user's networks.
        return usable.sortedBy { if (it is Inet4Address) 0 else 1 }
    }

    internal fun isPublic(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress || addr.isAnyLocalAddress
        ) return false
        val b = addr.address
        if (addr is Inet4Address && b.size == 4) {
            val a = b[0].toInt() and 0xFF
            val c = b[1].toInt() and 0xFF
            if (a == 0 || a == 10 || a == 127 || a >= 240) return false
            if (a == 100 && c in 64..127) return false // CGNAT 100.64/10
            if (a == 169 && c == 254) return false
            if (a == 172 && c in 16..31) return false
            if (a == 192 && c == 168) return false
            if (a == 198 && (c == 18 || c == 19)) return false // benchmarking
        }
        if (addr is Inet6Address && b.size == 16) {
            val a = b[0].toInt() and 0xFF
            if (a and 0xFE == 0xFC) return false // ULA fc00::/7
            if (a == 0xFE && (b[1].toInt() and 0xC0) == 0x80) return false // fe80::/10
        }
        return true
    }

    private fun requestVia(
        ip: InetAddress,
        sni: String,
        url: URL,
        method: String,
        payload: ByteArray?,
        userAgent: String,
    ): HttpResponse {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val socket = factory.createSocket() as SSLSocket
        socket.use { s ->
            s.connect(InetSocketAddress(ip, 443), 15000)
            s.soTimeout = 45000
            val params = s.sslParameters
            params.serverNames = listOf(SNIHostName(sni))
            // Hostname check is done manually against the SNI below;
            // the socket peer is an IP, so the built-in HTTPS check
            // would verify against the IP and always fail.
            params.endpointIdentificationAlgorithm = null
            if (Build.VERSION.SDK_INT >= 29) {
                params.applicationProtocols = arrayOf("http/1.1")
            }
            s.sslParameters = params
            s.startHandshake()
            val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
            if (!verifier.verify(sni, s.session)) {
                throw Exception("Certificate is not valid for SNI $sni")
            }
            val path = buildString {
                append(if (url.path.isNullOrEmpty()) "/" else url.path)
                if (!url.query.isNullOrEmpty()) append("?").append(url.query)
            }
            val head = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(url.host).append("\r\n")
                append("User-Agent: ").append(userAgent).append("\r\n")
                append("Accept: */*\r\n")
                if (payload != null) {
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ").append(payload.size).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            val out = s.outputStream
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            if (payload != null) out.write(payload)
            out.flush()
            return HttpWire.readResponse(BufferedInputStream(s.inputStream))
        }
    }
}
