package com.ashnob.gtun

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream

class ProtocolTest {
    @Test fun userAgentIsFullChrome() {
        // Cloudflare 403s short/Python UAs on workers.dev; keep the full Chrome UA.
        assertTrue(Engine.UA.contains("Chrome/120.0"))
        assertTrue(Engine.UA.length > 80)
    }

    @Test fun quotaMath() {
        // Cap scales with configured relays: 20,000 calls per Google account.
        assertEquals(20000, QuotaPolicy.dailyCap(0))
        assertEquals(20000, QuotaPolicy.dailyCap(1))
        assertEquals(40000, QuotaPolicy.dailyCap(2))
        assertEquals(60000, QuotaPolicy.dailyCap(3))
        assertEquals(0, QuotaPolicy.percent(0, 2))
        assertEquals(50, QuotaPolicy.percent(20000, 2))
        assertEquals(100, QuotaPolicy.percent(40000, 2))
    }

    @Test fun pollPolicyLightTrafficStaysCheap() {
        // Light Telegram: many connections but few bytes -> at most 2 in
        // flight, 1 poller, 5s poll wait. Build-6 allowed 8 pollers here.
        assertEquals(2, PollPolicy.maxInFlight(pending = 1024, down10s = 4096, active = true))
        assertEquals(1, PollPolicy.maxPollers(pending = 1024, down10s = 4096))
        assertEquals(5000, PollPolicy.pollWaitMs(1024, 4096, active = true, idleStreak = 0))
        assertEquals(1000L, PollPolicy.emptyPauseMs(1024, 4096))
    }

    @Test fun pollPolicyIdleBacksOff() {
        assertEquals(1, PollPolicy.maxInFlight(0, 0, active = false))
        assertEquals(4000, PollPolicy.pollWaitMs(0, 0, active = false, idleStreak = 0))
        assertEquals(8000, PollPolicy.pollWaitMs(0, 0, active = false, idleStreak = 1))
        assertEquals(15000, PollPolicy.pollWaitMs(0, 0, active = false, idleStreak = 5))
    }

    @Test fun pollPolicyBulkEarnsFullPool() {
        assertEquals(8, PollPolicy.maxInFlight(pending = 200000, down10s = 0, active = true))
        assertEquals(8, PollPolicy.maxInFlight(pending = 0, down10s = 300000, active = true))
        assertEquals(4, PollPolicy.maxInFlight(pending = 40000, down10s = 0, active = true))
    }

    @Test fun relayPoolRoundRobinHealthy() {
        val pool = RelayPool(3)
        assertEquals(0, pool.pick(0))
        assertEquals(1, pool.pick(0))
        assertEquals(2, pool.pick(0))
        assertEquals(0, pool.pick(0))
    }

    @Test fun relayPoolFailureCoolsDownAndFailsOver() {
        val pool = RelayPool(2)
        val first = pool.pick(0)
        pool.onFailure(first, 0)
        // Only the other relay is picked during the 1-minute cooldown.
        repeat(4) { assertEquals(1 - first, pool.pick(1000)) }
        assertEquals(59000L, pool.cooldownRemainingMs(first, 1000))
        assertTrue(pool.status(1000)[first].contains("cooldown"))
    }

    @Test fun relayPoolBackoffDoublesAndCaps() {
        val pool = RelayPool(1)
        var now = 0L
        val expected = listOf(60000L, 120000L, 240000L, 480000L, 900000L, 900000L)
        for (backoff in expected) {
            assertEquals(0, pool.pick(now)) // healthy or half-open probe
            pool.onFailure(0, now)
            assertEquals(backoff, pool.cooldownRemainingMs(0, now))
            assertEquals(-1, pool.pick(now + 1)) // all down: wait, no hammering
            now += backoff // cooldown expires -> half-open
        }
    }

    @Test fun relayPoolHalfOpenSingleProbe() {
        val pool = RelayPool(2)
        pool.onFailure(0, 0)
        pool.onFailure(1, 0)
        assertEquals(-1, pool.pick(1000))
        val probe = pool.pick(60000)
        assertTrue(probe in 0..1)
        assertEquals(-1, pool.pick(60000)) // second probe not allowed
        pool.onSuccess(probe)
        // Recovered relay is healthy again and gets picked.
        assertTrue(pool.status(60000)[probe].contains("healthy"))
        assertEquals(probe, pool.pick(60000))
    }

    @Test fun relayPoolSuccessResetsBackoff() {
        val pool = RelayPool(1)
        pool.onFailure(0, 0)
        assertEquals(0, pool.pick(60000))
        pool.onSuccess(0)
        pool.onFailure(0, 70000)
        assertEquals(60000L, pool.cooldownRemainingMs(0, 70000))
    }

    @Test fun relayPoolReleaseReturnsProbe() {
        val pool = RelayPool(1)
        pool.onFailure(0, 0)
        val probe = pool.pick(60000)
        pool.release(probe)
        assertEquals(0, pool.pick(60000))
    }

    @Test fun cryptoRoundTrip() {
        val plain = "{\"s\":\"abc\",\"wait\":1000,\"ops\":[]}"
        val env = GtCrypto.envelope("test-key-123", GtCrypto.AAD_REQ, plain)
        assertEquals(plain, GtCrypto.openEnvelope("test-key-123", GtCrypto.AAD_REQ, env))
    }

    @Test fun cryptoEnvelopeFormatHidesKeyAndPlaintext() {
        val env = GtCrypto.envelope("super-secret-key", GtCrypto.AAD_REQ, "{\"s\":\"session-xyz\"}")
        assertTrue(env.startsWith("{\"v\":2,\"n\":\""))
        assertTrue(env.contains("\",\"c\":\""))
        assertFalse(env.contains("super-secret-key"))
        assertFalse(env.contains("session-xyz"))
        // 12-byte nonce -> 16 base64 chars.
        val nonce = Regex("\"n\":\"([A-Za-z0-9+/=]+)\"").find(env)!!.groupValues[1]
        assertEquals(16, nonce.length)
    }

    @Test fun cryptoWrongKeyFails() {
        val env = GtCrypto.envelope("right-key", GtCrypto.AAD_RESP, "{\"r\":[]}")
        try {
            GtCrypto.openEnvelope("wrong-key", GtCrypto.AAD_RESP, env)
            fail("wrong key must not decrypt")
        } catch (e: Exception) { /* GCM tag check */ }
    }

    @Test fun cryptoWrongDirectionFails() {
        // A request envelope must never open as a response (AAD separation).
        val env = GtCrypto.envelope("k", GtCrypto.AAD_REQ, "{\"s\":\"x\"}")
        try {
            GtCrypto.openEnvelope("k", GtCrypto.AAD_RESP, env)
            fail("request must not decrypt as response")
        } catch (e: Exception) { /* expected */ }
    }

    @Test fun cryptoNonceIsRandomPerMessage() {
        val a = GtCrypto.envelope("k", GtCrypto.AAD_REQ, "same")
        val b = GtCrypto.envelope("k", GtCrypto.AAD_REQ, "same")
        assertFalse(a == b)
    }

    @Test fun sniOptionsList() {
        assertEquals(21, SniOptions.HOSTS.size)
        assertEquals("www.google.com", SniOptions.DEFAULT)
        assertEquals("www.google.com", SniOptions.HOSTS.first())
        assertEquals(SniOptions.DIRECT, SniOptions.HOSTS.last())
        assertTrue(SniOptions.HOSTS.all { it.endsWith(".google.com") })
        assertEquals(SniOptions.HOSTS.size, SniOptions.HOSTS.toSet().size)
        assertTrue(SniOptions.isFronted("www.google.com"))
        assertTrue(SniOptions.isFronted("mail.google.com"))
        assertFalse(SniOptions.isFronted(SniOptions.DIRECT))
        assertFalse(SniOptions.isFronted("example.com"))
        assertEquals("script.google.com (direct)", SniOptions.label(SniOptions.DIRECT))
        assertEquals("www.google.com", SniOptions.normalize("bogus.example"))
        assertEquals("drive.google.com", SniOptions.normalize("drive.google.com"))
    }

    @Test fun httpWireContentLength() {
        val raw = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 8\r\n\r\n{\"r\":[]}"
        val resp = HttpWire.readResponse(ByteArrayInputStream(raw.toByteArray()))
        assertEquals(200, resp.code)
        assertEquals("{\"r\":[]}", resp.body.toString(Charsets.UTF_8))
        assertEquals("application/json", resp.header("Content-Type"))
    }

    @Test fun httpWireChunked() {
        val raw = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nWiki\r\n5;ext=x\r\npedia\r\n0\r\nX-Trailer: 1\r\n\r\n"
        val resp = HttpWire.readResponse(ByteArrayInputStream(raw.toByteArray()))
        assertEquals(200, resp.code)
        assertEquals("Wikipedia", resp.body.toString(Charsets.UTF_8))
    }

    @Test fun httpWireRedirectLocation() {
        val raw = "HTTP/1.1 302 Found\r\nLocation: https://script.googleusercontent.com/macros/echo?x=1\r\nContent-Length: 0\r\n\r\n"
        val resp = HttpWire.readResponse(ByteArrayInputStream(raw.toByteArray()))
        assertEquals(302, resp.code)
        assertEquals("https://script.googleusercontent.com/macros/echo?x=1", resp.header("Location"))
        assertEquals(0, resp.body.size)
    }

    @Test fun relayCodecLegacyDefaultsEnabled() {
        // Build-17 format: plain URLs, one per line -> all enabled.
        val entries = RelayCodec.decode("https://script.google.com/macros/s/A/exec\nhttps://script.google.com/macros/s/B/exec")
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.enabled })
    }

    @Test fun relayCodecRoundTripToggle() {
        val entries = listOf(
            RelayEntry("https://script.google.com/macros/s/A/exec", false),
            RelayEntry("https://gtun-relay.vercel.app", true),
        )
        assertEquals(entries, RelayCodec.decode(RelayCodec.encode(entries)))
    }

    @Test fun frontingOnlyForGoogleRelays() {
        val g = "https://script.google.com/macros/s/A/exec"
        val v = "https://gtun-relay.vercel.app"
        assertTrue(SniOptions.useFronting("www.google.com", g))
        assertFalse(SniOptions.useFronting("www.google.com", v))
        assertFalse(SniOptions.useFronting(SniOptions.DIRECT, g))
        assertTrue(SniOptions.isGoogleRelay("https://script.googleusercontent.com/macros/echo"))
        assertFalse(SniOptions.isGoogleRelay(v))
        assertFalse(SniOptions.isGoogleRelay("not a url"))
    }

    @Test fun quotaCountsOnlyEnabledGoogleRelays() {
        val g = "https://script.google.com/macros/s/A/exec"
        val v = "https://gtun-relay.vercel.app"
        assertEquals(60000, QuotaPolicy.googleDailyCap(listOf(g, g, g)))
        assertEquals(20000, QuotaPolicy.googleDailyCap(listOf(g, v)))
        assertEquals(0, QuotaPolicy.googleDailyCap(listOf(v)))
        assertTrue(QuotaPolicy.hasNonGoogle(listOf(g, v)))
        assertFalse(QuotaPolicy.hasNonGoogle(listOf(g)))
        assertEquals(50, QuotaPolicy.googlePercent(10000, listOf(g, v)))
        assertEquals(0, QuotaPolicy.googlePercent(10000, listOf(v)))
    }
}
