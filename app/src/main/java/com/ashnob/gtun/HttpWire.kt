package com.ashnob.gtun

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Selectable Google SNI names for domain fronting the Apps Script relay.
 * Only Google hostnames work: the TLS certificate presented by Google's
 * edge must be valid for the chosen SNI, and Google routes by the HTTP
 * Host header (script.google.com) inside. Verified 2026-12-21 from
 * server 13: every name below returned the Apps Script 302 when used as
 * SNI with Host: script.google.com. "script.google.com" itself means
 * direct mode (no fronting, previous behaviour).
 */
object SniOptions {
    const val DIRECT = "script.google.com"
    const val DEFAULT = "www.google.com"
    val HOSTS: List<String> = listOf(
        "www.google.com",
        "mail.google.com",
        "drive.google.com",
        "docs.google.com",
        "calendar.google.com",
        "meet.google.com",
        "photos.google.com",
        "play.google.com",
        "accounts.google.com",
        "translate.google.com",
        "maps.google.com",
        "news.google.com",
        "scholar.google.com",
        "books.google.com",
        "earth.google.com",
        "contacts.google.com",
        "keep.google.com",
        "tasks.google.com",
        "chat.google.com",
        "classroom.google.com",
        DIRECT,
    )
    fun label(host: String): String =
        if (host == DIRECT) "script.google.com (direct)" else host
    fun isFronted(host: String): Boolean = host != DIRECT && host in HOSTS

    /** Google relays are Apps Script hosts; anything else (e.g. Vercel)
     *  must go direct — Google SNI fronting cannot reach it. */
    fun isGoogleRelay(url: String): Boolean {
        val host = try { java.net.URL(url).host.lowercase() } catch (e: Exception) { return false }
        return host == "script.google.com" || host.endsWith(".googleusercontent.com") ||
            host == "googleusercontent.com"
    }

    fun useFronting(sni: String, relayUrl: String): Boolean =
        isFronted(sni) && isGoogleRelay(relayUrl)
    fun normalize(host: String?): String =
        if (host != null && host in HOSTS) host else DEFAULT
}

data class HttpResponse(
    val code: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

/** Minimal HTTP/1.1 response reader for the fronted raw-TLS transport. */
object HttpWire {
    fun readResponse(input: InputStream): HttpResponse {
        val head = readHead(input)
        val lines = head.split("\r\n", "\n").filter { it.isNotEmpty() }
        require(lines.isNotEmpty()) { "Empty HTTP response" }
        val code = lines[0].split(" ").getOrNull(1)?.toIntOrNull()
            ?: throw Exception("Bad HTTP status line: ${lines[0]}")
        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] =
                line.substring(i + 1).trim()
        }
        val body = when {
            headers["transfer-encoding"]?.contains("chunked", true) == true ->
                readChunked(input)
            headers["content-length"] != null -> {
                val n = headers["content-length"]!!.toIntOrNull()
                    ?: throw Exception("Bad Content-Length")
                readExactly(input, n)
            }
            else -> input.readBytes()
        }
        return HttpResponse(code, headers, body)
    }

    private fun readHead(input: InputStream): String {
        val buf = ByteArrayOutputStream()
        var matched = 0 // progress matching \r\n\r\n
        while (buf.size() < 65536) {
            val b = input.read()
            if (b < 0) break
            buf.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
            // Tolerate bare \n\n terminators.
            val bytes = buf.toByteArray()
            if (bytes.size >= 2 && bytes[bytes.size - 1] == '\n'.code.toByte() &&
                bytes[bytes.size - 2] == '\n'.code.toByte()
            ) break
        }
        return buf.toString(Charsets.ISO_8859_1.name())
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw Exception("Unexpected end of HTTP body ($off/$n bytes)")
            off += r
        }
        return buf
    }

    private fun readLine(input: InputStream): String {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString(Charsets.ISO_8859_1.name())
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input).substringBefore(';').trim()
            val size = sizeLine.toIntOrNull(16)
                ?: throw Exception("Bad chunk size: $sizeLine")
            if (size == 0) {
                // Consume trailers up to the blank line.
                while (readLine(input).isNotEmpty()) { /* trailer */ }
                break
            }
            out.write(readExactly(input, size))
            readLine(input) // trailing CRLF after chunk data
        }
        return out.toByteArray()
    }
}
